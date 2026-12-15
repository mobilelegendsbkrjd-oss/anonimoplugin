package com.anonimo00.shared

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Prueba funcional compartida por los modulos que tienen un proveedor de
 * contenido verificable contra la web.
 *
 * Los providers usan APIs Android (Base64, Context y WebView), por lo que una
 * prueba JVM que los invoque directamente no representa de forma fiable la
 * app. tools/verify.mjs reproduce su logica contra los sitios reales y es el
 * mismo comprobador que usa el proyecto. Este wrapper permite ejecutarlo con
 * :Modulo:test y que Gradle detenga la publicacion si la prueba falla.
 */
class ProviderTest {
    @Test
    fun functionalProviderCheck() {
        val verifier = System.getProperty("providerVerifier").orEmpty()
        assumeTrue(
            "Este modulo no tiene una prueba publica automatizable",
            verifier.isNotBlank(),
        )

        val root = File(System.getProperty("projectRoot") ?: ".").absoluteFile
        val outputFile = File.createTempFile("provider-test-", ".log")
        val node = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            "node.exe"
        } else {
            "node"
        }

        try {
            val process = ProcessBuilder(node, "tools/verify.mjs", verifier)
                .directory(root)
                .redirectErrorStream(true)
                .redirectOutput(outputFile)
                .start()

            val finished = process.waitFor(10, TimeUnit.MINUTES)
            if (!finished) {
                process.destroyForcibly()
                throw AssertionError(
                    "La prueba funcional de '$verifier' supero el limite de 10 minutos",
                )
            }

            val output = outputFile.readText()
            if (process.exitValue() != 0) {
                // La salida del verificador se imprime en el log del CI: sin
                // esto un fallo en GitHub Actions no dice que fallo.
                println("===== salida del verificador de '$verifier' =====")
                println(output)
                println("===== fin de la salida del verificador =====")
            }
            assertEquals(
                "La prueba funcional de '$verifier' fallo:\n$output",
                0,
                process.exitValue(),
            )
        } finally {
            outputFile.delete()
        }
    }
}
