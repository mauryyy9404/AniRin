package com.anizen.ui.torrent

import webtor.app.EngineHost

internal interface TorrentTransport {
    fun requestEngine(method: String, path: String, body: ByteArray): ByteArray
    fun openPlayback(id: String, fileIndex: Int): Long
    fun readPlayback(handle: Long, offset: Long, size: Int, target: ByteArray): Int
    fun closePlayback(handle: Long)
}

internal class LocalTorrentTransport(private val host: EngineHost) : TorrentTransport {
    override fun requestEngine(method: String, path: String, body: ByteArray) = host.requestEngine(method, path, body)
    override fun openPlayback(id: String, fileIndex: Int) = host.openPlayback(id, fileIndex)
    override fun readPlayback(handle: Long, offset: Long, size: Int, target: ByteArray) =
        host.readPlayback(handle, offset, size, target)
    override fun closePlayback(handle: Long) = host.closePlayback(handle)
}

