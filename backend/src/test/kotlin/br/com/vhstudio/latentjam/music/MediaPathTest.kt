/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MediaPathTest {
    @Test
    fun allowsOnlyRegularFilesInsideTheLibraryWithoutSymlinkComponents() {
        val parent = Files.createTempDirectory("latentjam-path-test-")
        try {
            val library = Files.createDirectory(parent.resolve("music"))
            val album = Files.createDirectory(library.resolve("album"))
            val song = album.resolve("song.mp3")
            song.writeText("audio")

            assertEquals(song.toRealPath(), resolveMediaPath(library, "album/song.mp3"))
            assertFailsWith<IllegalArgumentException> { resolveMediaPath(library, "../outside.mp3") }
            assertFailsWith<IllegalArgumentException> { resolveMediaPath(library, "missing.mp3") }

            Files.createSymbolicLink(library.resolve("linked-album"), album)
            assertFailsWith<IllegalArgumentException> { resolveMediaPath(library, "linked-album/song.mp3") }

            val outside = parent.resolve("outside.mp3")
            outside.writeText("private")
            Files.createSymbolicLink(library.resolve("outside.mp3"), outside)
            assertFailsWith<IllegalArgumentException> { resolveMediaPath(library, "outside.mp3") }
        } finally {
            Files.walk(parent).use { paths ->
                paths.sorted(java.util.Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
            }
        }
    }
}
