package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class DecisionPrincipleCheckTest {
    @Test
    fun confirmedPrinciplesStayEncodedInTheRepoCheck() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "tools/check_decision_docs.sh").isFile }
        val process = ProcessBuilder("sh", "tools/check_decision_docs.sh")
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(output, 0, process.waitFor())
        assertEquals("decision docs: ok", output)
    }
}
