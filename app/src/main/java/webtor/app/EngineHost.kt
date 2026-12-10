package webtor.app

// The package, class and native method names are part of the upstream JNI ABI.
internal class EngineHost {
    external fun startEngine(downloadDir: ByteArray, maxPeers: Int): Int
    external fun requestEngine(method: String, path: String, body: ByteArray): ByteArray
    external fun openPlayback(id: String, fileIndex: Int): Long
    external fun readPlayback(handle: Long, offset: Long, size: Int, target: ByteArray): Int
    external fun closePlayback(handle: Long)

    companion object {
        init {
            System.loadLibrary("engine")
        }
    }
}
