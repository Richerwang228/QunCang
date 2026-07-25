package com.wangzexiang.quncang.export

import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ExternalSortBoundedFdTest {
    @Test
    fun thousandsOfInitialChunksAreMergedWithFixedFanInAndCleaned() {
        val root = createTempDirectory("bounded-sort-").toFile()
        val input = root.resolve("input")
        val output = root.resolve("output")
        try {
            input.bufferedWriter().use { writer ->
                for (value in 2_047 downTo 0) {
                    writer.write("%08d".format(value)); writer.newLine()
                }
            }
            LineExternalSorter(chunkRows = 1, mergeFanIn = 16).sort(input, output, root)
            assertEquals("00000000", output.useLines { it.first() })
            assertEquals("00002047", output.useLines { it.last() })
            assertTrue(root.listFiles().orEmpty().none { it.extension == "chunk" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readerOpenFailureClosesAlreadyOpenedReadersAndRemovesChunks() {
        val root = createTempDirectory("bounded-sort-open-failure-").toFile()
        val input = root.resolve("input")
        val output = root.resolve("output")
        val opened = mutableListOf<TrackingReader>()
        var attempts = 0
        try {
            input.writeText("b\na\n")
            val sorter = LineExternalSorter(chunkRows = 1, mergeFanIn = 16) { file ->
                attempts++
                if (attempts == 2) throw IOException("injected reader-open failure")
                TrackingReader(file).also(opened::add)
            }
            assertThrows(IOException::class.java) { sorter.sort(input, output, root) }
            assertEquals(1, opened.size)
            assertTrue(opened.single().closed)
            assertTrue(root.listFiles().orEmpty().none { it.extension == "chunk" })
        } finally {
            root.deleteRecursively()
        }
    }

    private class TrackingReader(file: File) : BufferedReader(FileReader(file)) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }
}
