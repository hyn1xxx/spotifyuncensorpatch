package com.spotify.esperanto.esperantoimpl

interface SingleCallback {
    fun resume(data: ByteArray?)
    fun setCancellable(cancellable: Any?)
}

interface StreamCallback {
    fun send(data: ByteArray?)
    fun cancel()
    fun setCancellable(cancellable: Any?)
}
