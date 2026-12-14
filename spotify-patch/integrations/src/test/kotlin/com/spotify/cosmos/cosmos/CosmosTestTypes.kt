package com.spotify.cosmos.cosmos

interface Lifetime {
    fun release()
}

class Request(
    val action: String,
    val uri: String,
    val body: ByteArray,
)

class Response(
    val status: Int,
    val uri: String,
    val body: ByteArray?,
)

interface ResolveCallback {
    fun onResolved(response: Response)
    fun onError(error: Throwable)
}
