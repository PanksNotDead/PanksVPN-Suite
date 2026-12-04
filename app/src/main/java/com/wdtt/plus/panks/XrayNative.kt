package com.wdtt.plus.panks

/** PanksVPN: JNI-мост к Xray-core (libxray.so, исходники в xray_android/). */
object XrayNative {
    init {
        System.loadLibrary("xray")
    }

    /** Пустая строка — успех, иначе текст ошибки. */
    external fun start(config: ByteArray, tunFd: Int, assetDir: ByteArray): String

    external fun stop(): String

    external fun version(): String
}
