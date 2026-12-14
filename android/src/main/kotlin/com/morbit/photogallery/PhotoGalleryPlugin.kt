package com.morbit.photogallery

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.database.Cursor.FIELD_TYPE_INTEGER
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler


class PhotoGalleryPlugin : FlutterPlugin, MethodCallHandler, ActivityAware {

    companion object {
        const val imageType = "image"
        const val videoType = "video"
        const val audioType = "audio"

        const val allAlbumId = "__ALL__"
        const val allAlbumName = "All"

        private const val TAG = "PhotoGallery"
        private const val THUMBNAIL_JPEG_QUALITY = 80

        /** Thumbnails decoded at once. */
        private const val THUMBNAIL_THREADS = 4

        /**
         * Extra threads allowed for cancelled decodes that are still running. MediaProvider
         * ignores the CancellationSignal for some files (a codec it cannot decode can take
         * 10 s to fail), so a cancelled decode may hold its thread long after its tile left
         * the screen. Bounded so a fling past many such files cannot flood MediaProvider.
         */
        private const val MAX_ABANDONED_THUMBNAILS = 4

        val imageMetadataProjection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.TITLE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.ORIENTATION,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED
        )

        val imageBriefMetadataProjection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.ORIENTATION,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED
        )

        val videoMetadataProjection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.TITLE,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED
        )

        val videoBriefMetadataProjection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED
        )

        val audioMetadataProjection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED
        )

        val audioBriefMetadataProjection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED
        )
    }

    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private var activity: Activity? = null

    // Thumbnails decode in parallel so a grid screen loads at once; listing and file
    // copies stay serial and on their own threads so they never block thumbnails.
    private val thumbnailExecutor = ThreadPoolExecutor(
        THUMBNAIL_THREADS, THUMBNAIL_THREADS, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
    )

    /** Guards [abandonedThumbnails], the pool size and [ThumbnailRequest]'s state flags. */
    private val thumbnailPoolLock = Any()
    private var abandonedThumbnails = 0
    private val queryExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val fileExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Thumbnail requests that carry a Dart `requestId`, so `cancelThumbnail` can drop
     * them. A grid that is flung past hundreds of tiles would otherwise leave every
     * one of their decodes queued ahead of the tiles that are now on screen.
     */
    private val thumbnailRequests = ConcurrentHashMap<Int, ThumbnailRequest>()

    private class ThumbnailRequest(private val result: MethodChannel.Result) {
        val signal = CancellationSignal()
        @Volatile
        var future: Future<*>? = null

        // Guarded by thumbnailPoolLock.
        var running = false
        var finished = false
        var abandoned = false

        // Main thread only.
        private var replied = false

        /** Replies once, on the main thread; a later reply (after a cancel) is dropped. */
        fun reply(send: (MethodChannel.Result) -> Unit) {
            if (replied) return
            replied = true
            send(result)
        }

        fun replyCancelled() = reply { it.error("CANCELLED", "Thumbnail request cancelled", null) }
    }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        context = flutterPluginBinding.applicationContext
        channel = MethodChannel(flutterPluginBinding.binaryMessenger, "photo_gallery")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        thumbnailExecutor.shutdown()
        queryExecutor.shutdown()
        fileExecutor.shutdown()
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivity() {
        activity = null
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    /**
     * Runs [block] on [executor] and always completes [result] on the main thread,
     * with an error instead of a silently dropped reply when [block] throws.
     */
    private fun runAsync(executor: ExecutorService, result: MethodChannel.Result, block: () -> Any?) {
        try {
            executor.execute {
                try {
                    // Unit can't go through the message codec; reply null instead.
                    val value = block().takeUnless { it == Unit }
                    mainHandler.post { result.success(value) }
                } catch (e: Throwable) {
                    // Throwable, not Exception: an OutOfMemoryError while decoding must
                    // still reply, or the Dart future never completes.
                    Log.e(TAG, "Platform call failed", e)
                    mainHandler.post { result.error(e.javaClass.simpleName, e.message, null) }
                }
            }
        } catch (e: RejectedExecutionException) {
            result.error("UNAVAILABLE", "Plugin is detached", null)
        }
    }

    /**
     * Like [runAsync], for a thumbnail that `cancelThumbnail(requestId)` may cancel.
     * A cancel replies `CANCELLED` at once; a decode already running is told through
     * the [CancellationSignal] and its late result is dropped.
     */
    private fun runCancellableThumbnail(
        requestId: Int,
        result: MethodChannel.Result,
        block: (CancellationSignal) -> ByteArray?
    ) {
        val request = ThumbnailRequest(result)
        // A reused id would orphan the earlier request: cancel that one first.
        thumbnailRequests.put(requestId, request)?.let { cancelRequest(it) }
        try {
            request.future = thumbnailExecutor.submit(Runnable {
                synchronized(thumbnailPoolLock) { request.running = true }
                try {
                    if (request.signal.isCanceled) return@Runnable
                    val value = block(request.signal)
                    mainHandler.post { request.reply { it.success(value) } }
                } catch (e: Throwable) {
                    if (e !is OperationCanceledException && !request.signal.isCanceled) {
                        Log.e(TAG, "Platform call failed", e)
                    }
                    mainHandler.post {
                        if (e is OperationCanceledException) request.replyCancelled()
                        else request.reply { it.error(e.javaClass.simpleName, e.message, null) }
                    }
                } finally {
                    thumbnailRequests.remove(requestId, request)
                    synchronized(thumbnailPoolLock) {
                        request.finished = true
                        if (request.abandoned) resizeThumbnailPool(-1)
                    }
                }
            })
        } catch (e: RejectedExecutionException) {
            thumbnailRequests.remove(requestId, request)
            request.reply { it.error("UNAVAILABLE", "Plugin is detached", null) }
        }
    }

    private fun cancelThumbnail(requestId: Int) {
        thumbnailRequests.remove(requestId)?.let { cancelRequest(it) }
    }

    /** Main thread only, like every reply. */
    private fun cancelRequest(request: ThumbnailRequest) {
        request.signal.cancel()
        // Drops the task from the queue if it has not started yet.
        request.future?.cancel(false)
        request.replyCancelled()
        synchronized(thumbnailPoolLock) {
            // A decode that keeps running after its cancel still holds a thread: add one
            // for the queued requests, given back when the decode ends.
            if (request.running && !request.finished && !request.abandoned &&
                abandonedThumbnails < MAX_ABANDONED_THUMBNAILS
            ) {
                request.abandoned = true
                resizeThumbnailPool(+1)
            }
        }
    }

    /** Holding [thumbnailPoolLock]. The maximum may never drop below the core size. */
    private fun resizeThumbnailPool(delta: Int) {
        abandonedThumbnails += delta
        val size = THUMBNAIL_THREADS + abandonedThumbnails
        if (delta > 0) {
            thumbnailExecutor.maximumPoolSize = size
            thumbnailExecutor.corePoolSize = size // starts a thread for the queue
        } else {
            thumbnailExecutor.corePoolSize = size // the spare thread ends once idle
            thumbnailExecutor.maximumPoolSize = size
        }
    }

    private fun MethodChannel.Result.missingArgument(name: String) =
        error("INVALID_ARGUMENT", "Missing required argument '$name'", null)

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "listAlbums" -> {
                val mediumType = call.argument<String>("mediumType")
                runAsync(queryExecutor, result) {
                    listAlbums(mediumType)
                }
            }

            "listMedia" -> {
                val albumId = call.argument<String>("albumId")
                    ?: return result.missingArgument("albumId")
                val mediumType = call.argument<String>("mediumType")
                val newest = call.argument<Boolean>("newest") ?: true
                val skip = call.argument<Int>("skip")
                val take = call.argument<Int>("take")
                val lightWeight = call.argument<Boolean>("lightWeight")
                runAsync(queryExecutor, result) {
                    listMedia(mediumType, albumId, newest, skip, take, lightWeight)
                }
            }

            "getMedium" -> {
                val mediumId = call.argument<String>("mediumId")
                    ?: return result.missingArgument("mediumId")
                val mediumType = call.argument<String>("mediumType")
                runAsync(queryExecutor, result) {
                    getMedium(mediumId, mediumType)
                }
            }

            "getThumbnail" -> {
                val mediumId = call.argument<String>("mediumId")
                    ?: return result.missingArgument("mediumId")
                val mediumType = call.argument<String>("mediumType")
                val width = call.argument<Int>("width")
                val height = call.argument<Int>("height")
                val highQuality = call.argument<Boolean>("highQuality")
                val requestId = call.argument<Int>("requestId")
                if (requestId == null) {
                    runAsync(thumbnailExecutor, result) {
                        getThumbnail(mediumId, mediumType, width, height, highQuality)
                    }
                } else {
                    runCancellableThumbnail(requestId, result) { signal ->
                        getThumbnail(mediumId, mediumType, width, height, highQuality, signal)
                    }
                }
            }

            "cancelThumbnail" -> {
                val requestId = call.argument<Int>("requestId")
                    ?: return result.missingArgument("requestId")
                cancelThumbnail(requestId)
                result.success(null)
            }

            "getVideoThumbnailFromPath" -> {
                val videoPath = call.argument<String>("videoPath")
                    ?: return result.missingArgument("videoPath")
                val width = call.argument<Int>("width")
                // Number, not Int: the codec sends values above Int.MAX_VALUE as Long.
                val timeMs = call.argument<Number>("timeMs")?.toLong()
                val quality = call.argument<Int>("quality")
                runAsync(thumbnailExecutor, result) {
                    getVideoThumbnailFromPath(videoPath, width, timeMs, quality)
                }
            }

            "getAlbumThumbnail" -> {
                val albumId = call.argument<String>("albumId")
                    ?: return result.missingArgument("albumId")
                val mediumType = call.argument<String>("mediumType")
                val newest = call.argument<Boolean>("newest") ?: true
                val width = call.argument<Int>("width")
                val height = call.argument<Int>("height")
                val highQuality = call.argument<Boolean>("highQuality")
                runAsync(thumbnailExecutor, result) {
                    getAlbumThumbnail(albumId, mediumType, newest, width, height, highQuality)
                }
            }

            "getFile" -> {
                val mediumId = call.argument<String>("mediumId")
                    ?: return result.missingArgument("mediumId")
                val mediumType = call.argument<String>("mediumType")
                val mimeType = call.argument<String>("mimeType")
                runAsync(fileExecutor, result) {
                    getFile(mediumId, mediumType, mimeType)
                }
            }

            "deleteMedium" -> {
                val mediumId = call.argument<String>("mediumId")
                    ?: return result.missingArgument("mediumId")
                val mediumType = call.argument<String>("mediumType")
                runAsync(fileExecutor, result) {
                    deleteMedium(mediumId, mediumType)
                }
            }

            "cleanCache" -> {
                runAsync(fileExecutor, result) {
                    cleanCache()
                }
            }

            "getAllMusicFiles" -> {
                runAsync(queryExecutor, result) {
                    getMusicDataJson()
                }
            }

            else -> result.notImplemented()
        }
    }



    private fun listAlbums(mediumType: String?): List<Map<String, Any?>> {
        return when (mediumType) {
            imageType -> {
                listImageAlbums().values.toList()
            }

            videoType -> {
                listVideoAlbums().values.toList()
            }

            audioType -> {
                listAudioAlbums().values.toList()
            }

            else -> {
                listAllAlbums().values.toList()
            }
        }
    }
    private fun getMusicDataJson(): String {
        val jsonRoot = JSONObject()

        try {
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DURATION
            )

            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection, null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIndex = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                    val artistIndex = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                    val titleIndex = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                    val dataIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                    val displayNameIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                    val durationIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)

                    do {
                        val fileJson = JSONObject().apply {
                            if (idIndex != -1) put("ID", cursor.getLong(idIndex))
                            if (artistIndex != -1) put("Artist", cursor.getString(artistIndex))
                            if (titleIndex != -1) put("Title", cursor.getString(titleIndex))
                            if (dataIndex != -1) put("Data", cursor.getString(dataIndex))
                            if (displayNameIndex != -1) put("DisplayName", cursor.getString(displayNameIndex))
                            if (durationIndex != -1) put("Duration", cursor.getLong(durationIndex))
                        }

                        if (dataIndex != -1) {
                            val path = cursor.getString(dataIndex)
                            val pathParts = path.split("/")
                            var currentLevel = jsonRoot

                            for (i in 0 until pathParts.size - 1) {
                                val part = pathParts[i]
                                currentLevel = if (!currentLevel.has(part)) {
                                    currentLevel.put(part, JSONObject())
                                    currentLevel.getJSONObject(part)
                                } else if (currentLevel.get(part) is JSONObject) {
                                    currentLevel.getJSONObject(part)
                                } else {
                                    // Handle the case where the existing entry is not a JSONObject
                                    continue
                                }
                            }

                            val musicArray = currentLevel.optJSONArray("mFiles") ?: JSONArray().also {
                                currentLevel.put("mFiles", it)
                            }
                            musicArray.put(fileJson)
                        }
                    } while (cursor.moveToNext())
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return jsonRoot.toString()
    }
    private fun listImageAlbums(): Map<String, Map<String, Any>> {
        this.context.run {
            var total = 0
            val albumHashMap = hashMapOf<String, HashMap<String, Any>>()

            val imageProjection = arrayOf(
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.BUCKET_ID
            )

            val imageCursor = this.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                imageProjection,
                null,
                null,
                null
            )

            imageCursor?.use { cursor ->
                val bucketColumn = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val bucketColumnId = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID)

                while (cursor.moveToNext()) {
                    val bucketId = cursor.getString(bucketColumnId)
                    val album = albumHashMap[bucketId]
                    if (album == null) {
                        val folderName = cursor.getString(bucketColumn)
                        albumHashMap[bucketId] = hashMapOf(
                            "id" to bucketId,
                            "name" to folderName,
                            "count" to 1
                        )
                    } else {
                        val count = album["count"] as Int
                        album["count"] = count + 1
                    }
                    total++
                }
            }

            val albumLinkedMap = linkedMapOf<String, Map<String, Any>>()
            albumLinkedMap[allAlbumId] = hashMapOf(
                "id" to allAlbumId,
                "name" to allAlbumName,
                "count" to total
            )
            albumLinkedMap.putAll(albumHashMap)
            return albumLinkedMap
        }
    }

    private fun listVideoAlbums(): Map<String, Map<String, Any>> {
        this.context.run {
            var total = 0
            val albumHashMap = hashMapOf<String, HashMap<String, Any>>()

            val videoProjection = arrayOf(
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.BUCKET_ID
            )

            val videoCursor = this.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                videoProjection,
                null,
                null,
                null
            )

            videoCursor?.use { cursor ->
                val bucketColumn = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val bucketColumnId = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_ID)

                while (cursor.moveToNext()) {
                    val bucketId = cursor.getString(bucketColumnId)
                    val album = albumHashMap[bucketId]
                    if (album == null) {
                        val folderName = cursor.getString(bucketColumn)
                        albumHashMap[bucketId] = hashMapOf(
                            "id" to bucketId,
                            "name" to folderName,
                            "count" to 1
                        )
                    } else {
                        val count = album["count"] as Int
                        album["count"] = count + 1
                    }
                    total++
                }
            }

            val albumLinkedMap = linkedMapOf<String, Map<String, Any>>()
            albumLinkedMap[allAlbumId] = hashMapOf(
                "id" to allAlbumId,
                "name" to allAlbumName,
                "count" to total
            )
            albumLinkedMap.putAll(albumHashMap)
            return albumLinkedMap
        }
    }

    private fun listAudioAlbums(): Map<String, Map<String, Any>> {
        this.context.run {
            var total = 0
            val albumHashMap = hashMapOf<String, HashMap<String, Any>>()

            val audioProjection = arrayOf(
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID
            )

            val audioCursor = this.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                audioProjection,
                null,
                null,
                null
            )

            audioCursor?.use { cursor ->
                val albumColumn = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val albumColumnId = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)

                while (cursor.moveToNext()) {
                    val albumId = cursor.getString(albumColumnId)
                    val album = albumHashMap[albumId]
                    if (album == null) {
                        val albumName = cursor.getString(albumColumn)
                        albumHashMap[albumId] = hashMapOf(
                            "id" to albumId,
                            "name" to albumName,
                            "count" to 1
                        )
                    } else {
                        val count = album["count"] as Int
                        album["count"] = count + 1
                    }
                    total++
                }
            }

            val albumLinkedMap = linkedMapOf<String, Map<String, Any>>()
            albumLinkedMap[allAlbumId] = hashMapOf(
                "id" to allAlbumId,
                "name" to allAlbumName,
                "count" to total
            )
            albumLinkedMap.putAll(albumHashMap)
            return albumLinkedMap
        }
    }

    private fun listAllAlbums(): Map<String, Map<String, Any?>> {
        val imageMap = this.listImageAlbums()
        val videoMap = this.listVideoAlbums()
        val albumMap = (imageMap.keys + videoMap.keys).associateWith {
            mapOf(
                "id" to it,
                "name" to imageMap[it]?.get("name"),
                "count" to (imageMap[it]?.get("count") ?: 0) as Int + (videoMap[it]?.get("count") ?: 0) as Int,
            )
        }
        return albumMap
    }

    private fun listMedia(
        mediumType: String?,
        albumId: String,
        newest: Boolean,
        skip: Int?,
        take: Int?,
        lightWeight: Boolean? = false
    ): Map<String, Any?> {
        return when (mediumType) {
            imageType -> {
                listImages(albumId, newest, skip, take, lightWeight)
            }

            videoType -> {
                listVideos(albumId, newest, skip, take, lightWeight)
            }

            audioType -> {
                listAudios(albumId, newest, skip, take, lightWeight)
            }

            else -> {
                val images = listImages(albumId, newest, null, null, lightWeight)["items"] as List<Map<String, Any?>>
                val videos = listVideos(albumId, newest, null, null, lightWeight)["items"] as List<Map<String, Any?>>
                val comparator = compareBy<Map<String, Any?>> { it["creationDate"] as Long }
                    .thenBy { it["modifiedDate"] as Long }
                var items = (images + videos).sortedWith(comparator)
                if (newest) {
                    items = items.reversed()
                }
                if (skip != null || take != null) {
                    val start = skip ?: 0
                    val total = items.size
                    val end = if (take == null) total else Integer.min(start + take, total)
                    items = items.subList(start, end)
                }
                mapOf(
                    "start" to (skip ?: 0),
                    "items" to items
                )
            }
        }
    }

    private fun listImages(
        albumId: String,
        newest: Boolean,
        skip: Int?,
        take: Int?,
        lightWeight: Boolean? = false
    ): Map<String, Any?> {
        val media = mutableListOf<Map<String, Any?>>()

        this.context.run {
            val projection = if (lightWeight == true) imageBriefMetadataProjection else imageMetadataProjection
            val imageCursor = getImageCursor(albumId, newest, projection, skip, take)

            imageCursor?.use { cursor ->
                while (cursor.moveToNext()) {
                    val metadata = if (lightWeight == true) getImageBriefMetadata(cursor) else getImageMetadata(cursor)
                    media.add(metadata)
                }
            }
        }

        return mapOf(
            "start" to (skip ?: 0),
            "items" to media
        )
    }

    private fun listVideos(
        albumId: String,
        newest: Boolean,
        skip: Int?,
        take: Int?,
        lightWeight: Boolean? = false
    ): Map<String, Any?> {
        val media = mutableListOf<Map<String, Any?>>()

        this.context.run {
            val projection = if (lightWeight == true) videoBriefMetadataProjection else videoMetadataProjection
            val videoCursor = getVideoCursor(albumId, newest, projection, skip, take)

            videoCursor?.use { cursor ->
                while (cursor.moveToNext()) {
                    val metadata = if (lightWeight == true) getVideoBriefMetadata(cursor) else getVideoMetadata(cursor)
                    media.add(metadata)
                }
            }
        }

        return mapOf(
            "start" to (skip ?: 0),
            "items" to media
        )
    }
    private fun listAudios(
        albumId: String,
        newest: Boolean,
        skip: Int?,
        take: Int?,
        lightWeight: Boolean? = false
    ): Map<String, Any?> {
        val media = mutableListOf<Map<String, Any?>>()

        this.context.run {
            val projection = if (lightWeight == true) audioBriefMetadataProjection else audioMetadataProjection
            val audioCursor = getAudioCursor(albumId, newest, projection, skip, take)

            audioCursor?.use { cursor ->
                while (cursor.moveToNext()) {
                    val metadata = if (lightWeight == true) getAudioBriefMetadata(cursor) else getAudioMetadata(cursor)
                    media.add(metadata)
                }
            }
        }

        return mapOf(
            "start" to (skip ?: 0),
            "items" to media
        )
    }

    private fun getMedium(mediumId: String, mediumType: String?): Map<String, Any?>? {
        return when (mediumType) {
            imageType -> {
                getImageMedia(mediumId)
            }

            videoType -> {
                getVideoMedia(mediumId)
            }

            audioType -> {
                getAudioMedia(mediumId)
            }

            else -> {
                getImageMedia(mediumId) ?: getVideoMedia(mediumId)
            }
        }
    }

    private fun getImageMedia(mediumId: String): Map<String, Any?>? {
        return this.context.run {
            val imageCursor = this.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                imageMetadataProjection,
                "${MediaStore.Images.Media._ID} = ?",
                arrayOf(mediumId),
                null
            )

            imageCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    return@run getImageMetadata(cursor)
                }
            }

            return@run null
        }
    }

    private fun getVideoMedia(mediumId: String): Map<String, Any?>? {
        return this.context.run {
            val videoCursor = this.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                videoMetadataProjection,
                "${MediaStore.Video.Media._ID} = ?",
                arrayOf(mediumId),
                null
            )

            videoCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    return@run getVideoMetadata(cursor)
                }
            }

            return@run null
        }
    }

    private fun getAudioMedia(mediumId: String): Map<String, Any?>? {
        return this.context.run {
            val audioCursor = this.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                audioMetadataProjection,
                "${MediaStore.Audio.Media._ID} = ?",
                arrayOf(mediumId),
                null
            )

            audioCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    return@run getAudioMetadata(cursor)
                }
            }

            return@run null
        }
    }

    private fun getThumbnail(
        mediumId: String,
        mediumType: String?,
        width: Int?,
        height: Int?,
        highQuality: Boolean?,
        signal: CancellationSignal? = null
    ): ByteArray? {
        return when (mediumType) {
            imageType -> {
                getImageThumbnail(mediumId, width, height, highQuality, signal)
            }

            videoType -> {
                getVideoThumbnail(mediumId, width, height, highQuality, signal)
            }

            /*audioType -> {
                getAudioThumbnail(mediumId, width, height, highQuality)
            }*/

            else -> {
               /* getImageThumbnail(mediumId, width, height, highQuality)
                    ?: getVideoThumbnail(mediumId, width, height, highQuality)*/
                return null
            }
        }
    }

    private fun getImageThumbnail(
        mediumId: String,
        width: Int?,
        height: Int?,
        highQuality: Boolean?,
        signal: CancellationSignal? = null
    ): ByteArray? {
        var byteArray: ByteArray? = null

        val bitmap: Bitmap? = this.context.run {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val widthSize = width ?: if (highQuality == true) 512 else 96
                    val heightSize = height ?: if (highQuality == true) 384 else 96
                    this.contentResolver.loadThumbnail(
                        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediumId.toLong()),
                        Size(widthSize, heightSize),
                        signal
                    )
                } catch (e: OperationCanceledException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            } else {
                val kind =
                    if (highQuality == true) MediaStore.Images.Thumbnails.MINI_KIND
                    else MediaStore.Images.Thumbnails.MICRO_KIND
                MediaStore.Images.Thumbnails.getThumbnail(
                    this.contentResolver, mediumId.toLong(),
                    kind, null
                )
            }
        }
        bitmap?.run {
            if (signal?.isCanceled == true) {
                // Cancelled after the decode: skip the JPEG encode nobody will read.
                recycle()
                throw OperationCanceledException()
            }
            ByteArrayOutputStream().use { stream ->
                this.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, stream)
                byteArray = stream.toByteArray()
            }
            recycle()
        }

        return byteArray
    }

    private fun getVideoThumbnail(
        mediumId: String,
        width: Int?,
        height: Int?,
        highQuality: Boolean?,
        signal: CancellationSignal? = null
    ): ByteArray? {
        var byteArray: ByteArray? = null

        val bitmap: Bitmap? = this.context.run {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val widthSize = width ?: if (highQuality == true) 512 else 96
                    val heightSize = height ?: if (highQuality == true) 384 else 96
                    this.contentResolver.loadThumbnail(
                        ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediumId.toLong()),
                        Size(widthSize, heightSize),
                        signal
                    )
                } catch (e: OperationCanceledException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            } else {
                val kind =
                    if (highQuality == true) MediaStore.Video.Thumbnails.MINI_KIND
                    else MediaStore.Video.Thumbnails.MICRO_KIND
                MediaStore.Video.Thumbnails.getThumbnail(
                    this.contentResolver, mediumId.toLong(),
                    kind, null
                )
            }
        }
        bitmap?.run {
            if (signal?.isCanceled == true) {
                // Cancelled after the decode: skip the JPEG encode nobody will read.
                recycle()
                throw OperationCanceledException()
            }
            ByteArrayOutputStream().use { stream ->
                this.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, stream)
                byteArray = stream.toByteArray()
            }
            recycle()
        }

        return byteArray
    }

    private fun getAlbumThumbnail(
        albumId: String,
        mediumType: String?,
        newest: Boolean,
        width: Int?,
        height: Int?,
        highQuality: Boolean?
    ): ByteArray? {
        return when (mediumType) {
            imageType -> {
                getImageAlbumThumbnail(albumId, newest, width, height, highQuality)
            }

            videoType -> {
                getVideoAlbumThumbnail(albumId, newest, width, height, highQuality)
            }

            else -> {
                getAllAlbumThumbnail(albumId, newest, width, height, highQuality)
            }
        }
    }

    private fun getImageAlbumThumbnail(
        albumId: String,
        newest: Boolean,
        width: Int?,
        height: Int?,
        highQuality: Boolean?
    ): ByteArray? {
        return this.context.run {
            val projection = arrayOf(MediaStore.Images.Media._ID)

            val imageCursor = getImageCursor(albumId, newest, projection, null, 1)

            imageCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idColumn = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                    val id = cursor.getLong(idColumn)
                    return@run getImageThumbnail(id.toString(), width, height, highQuality)
                }
            }

            return@run null
        }
    }

    private fun getVideoAlbumThumbnail(
        albumId: String,
        newest: Boolean,
        width: Int?,
        height: Int?,
        highQuality: Boolean?
    ): ByteArray? {
        return this.context.run {
            val projection = arrayOf(MediaStore.Video.Media._ID)

            val videoCursor = getVideoCursor(albumId, newest, projection, null, 1)

            videoCursor?.use { cursor ->
                if (cursor.moveToNext()) {
                    val idColumn = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                    val id = cursor.getLong(idColumn)
                    return@run getVideoThumbnail(id.toString(), width, height, highQuality)
                }
            }

            return@run null
        }
    }

    private fun getAllAlbumThumbnail(
        albumId: String,
        newest: Boolean,
        width: Int?,
        height: Int?,
        highQuality: Boolean?
    ): ByteArray? {
        return this.context.run {
            val imageProjection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
            )

            val imageCursor = getImageCursor(albumId, newest, imageProjection, null, 1)

            var imageId: Long? = null
            var imageDateAdded: Long? = null
            var imageDateModified: Long? = null
            imageCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idColumn = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                    val dateAddedColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                    val dateModifiedColumn =
                        cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                    imageId = cursor.getLong(idColumn)
                    imageDateAdded = cursor.getLong(dateAddedColumn) * 1000
                    imageDateModified = cursor.getLong(dateModifiedColumn) * 1000
                }
            }

            val videoProjection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.DATE_MODIFIED,
            )

            val videoCursor = getVideoCursor(albumId, newest, videoProjection, null, 1)

            var videoId: Long? = null
            var videoDateAdded: Long? = null
            var videoDateModified: Long? = null
            videoCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idColumn = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                    val dateAddedColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                    val dateModifiedColumn =
                        cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                    videoId = cursor.getLong(idColumn)
                    videoDateAdded = cursor.getLong(dateAddedColumn) * 1000
                    videoDateModified = cursor.getLong(dateModifiedColumn) * 1000
                }
            }

            if (imageId != null && videoId != null) {
                if (newest && imageDateAdded!! > videoDateAdded!! || !newest && imageDateAdded!! < videoDateAdded!!) {
                    return@run getImageThumbnail(imageId.toString(), width, height, highQuality)
                }
                if (newest && imageDateAdded!! < videoDateAdded!! || !newest && imageDateAdded!! > videoDateAdded!!) {
                    return@run getVideoThumbnail(videoId.toString(), width, height, highQuality)
                }
                if (newest && imageDateModified!! >= videoDateModified!! || !newest && imageDateModified!! <= videoDateModified!!) {
                    return@run getImageThumbnail(imageId.toString(), width, height, highQuality)
                }
                return@run getVideoThumbnail(videoId.toString(), width, height, highQuality)
            }

            if (imageId != null) {
                return@run getImageThumbnail(imageId.toString(), width, height, highQuality)
            }

            if (videoId != null) {
                return@run getVideoThumbnail(videoId.toString(), width, height, highQuality)
            }

            return@run null
        }
    }

    // Pre-R MediaStore takes paging in the sort order string. SQLite needs LIMIT
    // before OFFSET, and OFFSET only after a LIMIT (-1 means no limit).
    private fun pagedSortOrder(orderBy: String, skip: Int?, take: Int?): String {
        if (skip == null && take == null) return orderBy
        val limit = "LIMIT ${take ?: -1}"
        return if (skip != null) "$orderBy $limit OFFSET $skip" else "$orderBy $limit"
    }

    private fun getImageCursor(
        albumId: String,
        newest: Boolean,
        projection: Array<String>,
        skip: Int?,
        take: Int?
    ): Cursor? {
        this.context.run {
            val isSelection = albumId != allAlbumId
            val selection = if (isSelection) "${MediaStore.Images.Media.BUCKET_ID} = ?" else null
            val selectionArgs = if (isSelection) arrayOf(albumId) else null
            val orderBy = if (newest) {
                "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            } else {
                "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media.DATE_MODIFIED} ASC"
            }

            val imageCursor: Cursor?

            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                imageCursor = this.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    android.os.Bundle().apply {
                        // Selection
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                        // Sort
                        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, orderBy)
                        // Offset & Limit
                        if (skip != null) putInt(ContentResolver.QUERY_ARG_OFFSET, skip)
                        if (take != null) putInt(ContentResolver.QUERY_ARG_LIMIT, take)
                    },
                    null
                )
            } else {
                imageCursor = this.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    pagedSortOrder(orderBy, skip, take)
                )
            }

            return imageCursor
        }
    }

    private fun getVideoCursor(
        albumId: String,
        newest: Boolean,
        projection: Array<String>,
        skip: Int?,
        take: Int?
    ): Cursor? {
        this.context.run {
            val isSelection = albumId != allAlbumId
            val selection = if (isSelection) "${MediaStore.Video.Media.BUCKET_ID} = ?" else null
            val selectionArgs = if (isSelection) arrayOf(albumId) else null
            val orderBy = if (newest) {
                "${MediaStore.Video.Media.DATE_ADDED} DESC, ${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            } else {
                "${MediaStore.Video.Media.DATE_ADDED} ASC, ${MediaStore.Video.Media.DATE_MODIFIED} ASC"
            }

            val videoCursor: Cursor?

            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                videoCursor = this.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    android.os.Bundle().apply {
                        // Selection
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                        // Sort
                        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, orderBy)
                        // Offset & Limit
                        if (skip != null) putInt(ContentResolver.QUERY_ARG_OFFSET, skip)
                        if (take != null) putInt(ContentResolver.QUERY_ARG_LIMIT, take)
                    },
                    null
                )
            } else {
                videoCursor = this.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    pagedSortOrder(orderBy, skip, take)
                )
            }

            return videoCursor
        }
    }


    private fun getAudioCursor(
        albumId: String,
        newest: Boolean,
        projection: Array<String>,
        skip: Int?,
        take: Int?
    ): Cursor? {
        this.context.run {
            val isSelection = albumId != allAlbumId
            val selection = if (isSelection) "${MediaStore.Audio.Media.BUCKET_ID} = ?" else null
            val selectionArgs = if (isSelection) arrayOf(albumId) else null
            val orderBy = if (newest) {
                "${MediaStore.Audio.Media.DATE_ADDED} DESC, ${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            } else {
                "${MediaStore.Audio.Media.DATE_ADDED} ASC, ${MediaStore.Audio.Media.DATE_MODIFIED} ASC"
            }

            val audioCursor: Cursor?

            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                audioCursor = this.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    android.os.Bundle().apply {
                        // Selection
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                        // Sort
                        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, orderBy)
                        // Offset & Limit
                        if (skip != null) putInt(ContentResolver.QUERY_ARG_OFFSET, skip)
                        if (take != null) putInt(ContentResolver.QUERY_ARG_LIMIT, take)
                    },
                    null
                )
            } else {
                audioCursor = this.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    pagedSortOrder(orderBy, skip, take)
                )
            }

            return audioCursor
        }
    }

    private fun getFile(mediumId: String, mediumType: String?, mimeType: String?): String? {
        return when (mediumType) {
            imageType -> {
                getImageFile(mediumId, mimeType = mimeType)
            }

            videoType -> {
                getVideoFile(mediumId)
            }

            else -> {
                getImageFile(mediumId, mimeType = mimeType) ?: getVideoFile(mediumId)
            }
        }
    }

    private fun getImageFile(mediumId: String, mimeType: String? = null): String? {
        return this.context.run {
            mimeType?.let {
                val type = this.contentResolver.getType(
                    ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        mediumId.toLong()
                    )
                )
                if (it != type) {
                    return@run cacheImage(mediumId, it)
                }
            }

            val imageCursor = this.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media.DATA),
                "${MediaStore.Images.Media._ID} = ?",
                arrayOf(mediumId),
                null
            )

            imageCursor?.use { cursor ->
                if (cursor.moveToNext()) {
                    val dataColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                    return@run cursor.getString(dataColumn)
                }
            }

            return@run null
        }
    }

    private fun getVideoFile(mediumId: String): String? {
        return this.context.run {
            val videoCursor = this.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media.DATA),
                "${MediaStore.Video.Media._ID} = ?",
                arrayOf(mediumId),
                null
            )

            videoCursor?.use { cursor ->
                if (cursor.moveToNext()) {
                    val dataColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                    return@run cursor.getString(dataColumn)
                }
            }

            return@run null
        }
    }

    private fun cacheImage(mediumId: String, mimeType: String): String? {
        val bitmap: Bitmap? = this.context.run {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    ImageDecoder.decodeBitmap(
                        ImageDecoder.createSource(
                            this.contentResolver,
                            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediumId.toLong())
                        )
                    )
                } catch (e: Exception) {
                    null
                }
            } else {
                MediaStore.Images.Media.getBitmap(
                    this.contentResolver,
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediumId.toLong())
                )
            }
        }

        return bitmap?.let {
            val compressFormat: Bitmap.CompressFormat
            when (mimeType) {
                "image/jpeg" -> {
                    val path = File(getCachePath(), "$mediumId.jpeg")
                    val out = FileOutputStream(path)
                    compressFormat = Bitmap.CompressFormat.JPEG
                    it.compress(compressFormat, 100, out)
                    path.absolutePath
                }

                "image/png" -> {
                    val path = File(getCachePath(), "$mediumId.png")
                    val out = FileOutputStream(path)
                    compressFormat = Bitmap.CompressFormat.PNG
                    it.compress(compressFormat, 100, out)
                    path.absolutePath
                }

                "image/webp" -> {
                    val path = File(getCachePath(), "$mediumId.webp")
                    val out = FileOutputStream(path)
                    compressFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSLESS
                    } else {
                        Bitmap.CompressFormat.WEBP
                    }
                    it.compress(compressFormat, 100, out)
                    path.absolutePath
                }

                else -> {
                    null
                }
            }
        }
    }

    private fun getImageMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Images.Media._ID)
        val filenameColumn = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
        val titleColumn = cursor.getColumnIndex(MediaStore.Images.Media.TITLE)
        val widthColumn = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
        val heightColumn = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
        val sizeColumn = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
        val orientationColumn = cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION)
        val mimeColumn = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val filename = cursor.getString(filenameColumn)
        val title = cursor.getString(titleColumn)
        val width = cursor.getLong(widthColumn)
        val height = cursor.getLong(heightColumn)
        val size = cursor.getLong(sizeColumn)
        val orientation = cursor.getLong(orientationColumn)
        val mimeType = cursor.getString(mimeColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "filename" to filename,
            "title" to title,
            "mediumType" to imageType,
            "width" to width,
            "height" to height,
            "size" to size,
            "orientation" to orientationDegree2Value(orientation),
            "mimeType" to mimeType,
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }

    private fun getImageBriefMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Images.Media._ID)
        val widthColumn = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
        val heightColumn = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
        val orientationColumn = cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val width = cursor.getLong(widthColumn)
        val height = cursor.getLong(heightColumn)
        val orientation = cursor.getLong(orientationColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "mediumType" to imageType,
            "width" to width,
            "height" to height,
            "orientation" to orientationDegree2Value(orientation),
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }

    private fun getVideoMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Video.Media._ID)
        val filenameColumn = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
        val titleColumn = cursor.getColumnIndex(MediaStore.Video.Media.TITLE)
        val widthColumn = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
        val heightColumn = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
        val sizeColumn = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
        val mimeColumn = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)
        val durationColumn = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val filename = cursor.getString(filenameColumn)
        val title = cursor.getString(titleColumn)
        val width = cursor.getLong(widthColumn)
        val height = cursor.getLong(heightColumn)
        val size = cursor.getLong(sizeColumn)
        val mimeType = cursor.getString(mimeColumn)
        val duration = cursor.getLong(durationColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "filename" to filename,
            "title" to title,
            "mediumType" to videoType,
            "width" to width,
            "height" to height,
            "size" to size,
            "mimeType" to mimeType,
            "duration" to duration,
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }


    private fun getVideoBriefMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Video.Media._ID)
        val widthColumn = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
        val heightColumn = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
        val durationColumn = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val width = cursor.getLong(widthColumn)
        val height = cursor.getLong(heightColumn)
        val duration = cursor.getLong(durationColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "mediumType" to videoType,
            "width" to width,
            "height" to height,
            "duration" to duration,
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }

    private fun getAudioMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
        val filenameColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
        val titleColumn = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
        val sizeColumn = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
        val mimeColumn = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
        val durationColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val filename = cursor.getString(filenameColumn)
        val title = cursor.getString(titleColumn)
        val size = cursor.getLong(sizeColumn)
        val mimeType = cursor.getString(mimeColumn)
        val duration = cursor.getLong(durationColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "filename" to filename,
            "title" to title,
            "mediumType" to videoType,
            "size" to size,
            "mimeType" to mimeType,
            "duration" to duration,
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }

    private fun getAudioBriefMetadata(cursor: Cursor): Map<String, Any?> {
        val idColumn = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
        val durationColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
        val dateAddedColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
        val dateModifiedColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)

        val id = cursor.getLong(idColumn)
        val duration = cursor.getLong(durationColumn)
        var dateAdded: Long? = null
        if (cursor.getType(dateAddedColumn) == FIELD_TYPE_INTEGER) {
            dateAdded = cursor.getLong(dateAddedColumn) * 1000
        }
        var dateModified: Long? = null
        if (cursor.getType(dateModifiedColumn) == FIELD_TYPE_INTEGER) {
            dateModified = cursor.getLong(dateModifiedColumn) * 1000
        }

        return mapOf(
            "id" to id.toString(),
            "mediumType" to audioType,
            "duration" to duration,
            "creationDate" to dateAdded,
            "modifiedDate" to dateModified
        )
    }

    private fun orientationDegree2Value(degree: Long): Int {
        return when (degree) {
            0L -> 1
            90L -> 8
            180L -> 3
            270L -> 6
            else -> 0
        }
    }

    private fun getCachePath(): File {
        return this.context.run {
            val cachePath = File(this.cacheDir, "photo_gallery")
            if (!cachePath.exists()) {
                cachePath.mkdirs()
            }
            return@run cachePath
        }
    }

    private fun deleteMedium(mediumId: String, mediumType: String?) {
        when (mediumType) {
            imageType -> {
                deleteImageMedium(mediumId)
            }

            videoType -> {
                deleteVideoMedium(mediumId)
            }

            else -> {
                deleteImageMedium(mediumId)
                deleteVideoMedium(mediumId)
            }
        }
    }


    private fun deleteImageMedium(mediumId: String) {
        this.context.run {
            val selection = "${MediaStore.Images.Media._ID} = ?"
            val selectionArgs = arrayOf(mediumId)
            val imageCursor = this.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                null,
                selection,
                selectionArgs,
                null
            )
            imageCursor?.use {
                if (it.count > 0) {
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                        val pendingIntent = MediaStore.createTrashRequest(
                            this.contentResolver,
                            Collections.singleton(
                                ContentUris.withAppendedId(
                                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                    mediumId.toLong()
                                )
                            ),
                            true
                        )
                        activity?.startIntentSenderForResult(
                            pendingIntent.intentSender,
                            0,
                            null,
                            0,
                            0,
                            0
                        )
                    } else {
                        try {
                            this.contentResolver.delete(
                                ContentUris.withAppendedId(
                                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                    mediumId.toLong()
                                ),
                                selection,
                                selectionArgs
                            )
                        } catch (e: SecurityException) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val securityException = e as? RecoverableSecurityException ?: throw e
                                val intentSender = securityException.userAction.actionIntent.intentSender
                                activity?.startIntentSenderForResult(
                                    intentSender,
                                    0,
                                    null,
                                    0,
                                    0,
                                    0
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun deleteVideoMedium(mediumId: String) {
        this.context.run {
            val selection = "${MediaStore.Video.Media._ID} = ?"
            val selectionArgs = arrayOf(mediumId)
            val videoCursor = this.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                null,
                selection,
                selectionArgs,
                null
            )
            videoCursor?.use {
                if (it.count > 0) {
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                        val pendingIntent = MediaStore.createTrashRequest(
                            this.contentResolver,
                            Collections.singleton(
                                ContentUris.withAppendedId(
                                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                                    mediumId.toLong()
                                )
                            ),
                            true
                        )
                        activity?.startIntentSenderForResult(
                            pendingIntent.intentSender,
                            0,
                            null,
                            0,
                            0,
                            0
                        )
                    } else {
                        try {
                            this.contentResolver.delete(
                                ContentUris.withAppendedId(
                                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                                    mediumId.toLong()
                                ),
                                selection,
                                selectionArgs
                            )
                        } catch (e: SecurityException) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val securityException = e as? RecoverableSecurityException ?: throw e
                                val intentSender = securityException.userAction.actionIntent.intentSender
                                activity?.startIntentSenderForResult(
                                    intentSender,
                                    0,
                                    null,
                                    0,
                                    0,
                                    0
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun cleanCache() {
        val cachePath = getCachePath()
        cachePath.deleteRecursively()
    }

    private fun getVideoThumbnailFromPath(videoPath: String, width: Int?, timeMs: Long?, quality: Int?): ByteArray? {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)

            val timeUs = (timeMs ?: 0L) * 1000L
            val frame = retriever.getFrameAtTime(timeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null

            // Resize bitmap if width is specified and not -1
            val bitmap = if (width != null && width != -1 && width != frame.width) {
                val aspectRatio = frame.height.toFloat() / frame.width.toFloat()
                val targetHeight = (width * aspectRatio).toInt()
                Bitmap.createScaledBitmap(frame, width, targetHeight, true).also { frame.recycle() }
            } else {
                frame
            }

            return ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality ?: 100, stream)
                bitmap.recycle()
                stream.toByteArray()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting video thumbnail: ${e.message}")
            return null
        } finally {
            // release() can throw on API 29+; don't let it replace a valid frame.
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to release MediaMetadataRetriever", e)
            }
        }
    }
}
