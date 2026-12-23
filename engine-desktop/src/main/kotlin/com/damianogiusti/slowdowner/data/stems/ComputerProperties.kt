package com.damianogiusti.slowdowner.data.stems

import java.lang.management.ManagementFactory

/**
 * What the log says about the computer when the model fails there: the CPU family (Windows only, as
 * "Intel64 Family 6 Model 60 Stepping 3, GenuineIntel"), the number of cores and the memory in GB.
 * Nothing here names the computer or its owner.
 */
internal fun computerProperties(cpu: String? = System.getenv("PROCESSOR_IDENTIFIER")): Map<String, String> = buildMap {
    cpu?.takeIf { it.isNotBlank() }?.let { put("cpu", it) }
    put("cores", Runtime.getRuntime().availableProcessors().toString())
    val system = ManagementFactory.getOperatingSystemMXBean()
    if (system is com.sun.management.OperatingSystemMXBean) {
        put("memoryGb", gigabytes(system.totalMemorySize))
        put("freeMemoryGb", gigabytes(system.freeMemorySize))
    }
}

private fun gigabytes(bytes: Long): String = ((bytes + (1L shl 29)) shr 30).toString()
