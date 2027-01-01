package com.antoxa78.bitperfectplayer

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import java.lang.reflect.Proxy

/** Minimal stateful [Player] proxy for JVM regression tests. */
internal class TestPlayer(initialItems: List<MediaItem> = emptyList()) {
    var items: MutableList<MediaItem> = initialItems.toMutableList()
    var index: Int = 0
    var playWhenReady: Boolean = false
    var playbackState: Int = Player.STATE_IDLE
    var isPlaying: Boolean = false
    var positionMs: Long = 0L
    var repeatMode: Int = Player.REPEAT_MODE_OFF
    var shuffleMode: Boolean = false
    var onPause: (() -> Unit)? = null
    val calls = mutableListOf<String>()

    val player: Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "TestPlayer"
            "getMediaItemCount" -> items.size
            "getMediaItemAt" -> items[args!![0] as Int]
            "getCurrentMediaItemIndex" -> index.coerceAtLeast(0)
            "getCurrentMediaItem" -> items.getOrNull(index)
            "getPlayWhenReady" -> playWhenReady
            "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; calls += "playWhenReady=$playWhenReady" }
            "isPlaying" -> isPlaying
            "getPlaybackState" -> playbackState
            "setMediaItem" -> {
                items.clear()
                items.add(args!![0] as MediaItem)
                index = 0
                positionMs = 0L
                calls += "setMediaItem"
            }
            "setMediaItems" -> {
                @Suppress("UNCHECKED_CAST")
                items = (args!![0] as List<MediaItem>).toMutableList()
                index = args.getOrNull(1) as? Int ?: 0
                positionMs = (args.getOrNull(2) as? Number)?.toLong() ?: 0L
                calls += "setMediaItems"
            }
            "replaceMediaItem" -> {
                items[args!![0] as Int] = args[1] as MediaItem
                calls += "replaceMediaItem"
            }
            "addMediaItem" -> {
                if (args!!.size == 1) {
                    items.add(args[0] as MediaItem)
                } else {
                    items.add((args[0] as Int).coerceIn(0, items.size), args[1] as MediaItem)
                }
                calls += "addMediaItem"
            }
            "removeMediaItem" -> {
                val at = args!![0] as Int
                if (at in items.indices) items.removeAt(at)
                if (index >= items.size) index = (items.size - 1).coerceAtLeast(0)
                calls += "removeMediaItem"
            }
            "clearMediaItems" -> { items.clear(); index = 0; calls += "clearMediaItems" }
            "prepare" -> { calls += "prepare" }
            "play" -> { playWhenReady = true; calls += "play" }
            "pause" -> { playWhenReady = false; calls += "pause"; onPause?.invoke() }
            "stop" -> { playbackState = Player.STATE_IDLE; calls += "stop" }
            "seekTo" -> {
                positionMs = when (val first = args!![0]) {
                    is Number -> first.toLong()
                    else -> args.getOrNull(1) as? Long ?: positionMs
                }
                calls += "seekTo($positionMs)"
            }
            "getDuration" -> C.TIME_UNSET
            "getCurrentPosition" -> positionMs
            "getRepeatMode" -> repeatMode
            "setRepeatMode" -> { repeatMode = args!![0] as Int; calls += "repeat=$repeatMode" }
            "getShuffleModeEnabled" -> shuffleMode
            "setShuffleModeEnabled" -> { shuffleMode = args!![0] as Boolean; calls += "shuffle=$shuffleMode" }
            else -> defaultReturn(method.returnType)
        }
    } as Player

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Short::class.javaPrimitiveType -> 0.toShort()
        Byte::class.javaPrimitiveType -> 0.toByte()
        Char::class.javaPrimitiveType -> '\u0000'
        else -> null
    }
}
