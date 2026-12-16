package dev.webcam

interface StreamServer {
    val host: String
    val port: Int
    fun start()
    fun stop()
}
