package com.damianogiusti.slowdowner.desktop.fake

import com.damianogiusti.slowdowner.logging.Logger

/** Keeps every warning and error, so a test can check what a failure logs. */
class RecordingLogger : Logger {

    data class Line(val level: Char, val message: String, val throwable: Throwable?, val properties: Map<String, String>)

    private val recorded = mutableListOf<Line>()

    val lines: List<Line> get() = recorded

    override fun d(message: String, properties: Map<String, String>) = Unit

    override fun i(message: String, properties: Map<String, String>) = Unit

    override fun w(message: String, throwable: Throwable?, properties: Map<String, String>) {
        recorded += Line('W', message, throwable, properties)
    }

    override fun e(message: String, throwable: Throwable?, properties: Map<String, String>) {
        recorded += Line('E', message, throwable, properties)
    }
}
