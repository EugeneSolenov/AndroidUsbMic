package com.usbmic.app

import java.io.BufferedReader
import java.io.InputStreamReader

object RootShell {

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    fun isRootAvailable(): Boolean {
        return try {
            val res = exec("id")
            res.isSuccess && res.stdout.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    fun exec(script: String): Result {
        val process = ProcessBuilder("su", "-c", "sh").start()
        process.outputStream.bufferedWriter().use { writer ->
            writer.write(script)
            if (!script.endsWith("\n")) writer.write("\n")
            writer.write("exit\n")
            writer.flush()
        }

        val stdout = StringBuilder()
        val stderr = StringBuilder()

        val outThread = Thread {
            BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    stdout.append(line).append('\n')
                }
            }
        }
        val errThread = Thread {
            BufferedReader(InputStreamReader(process.errorStream)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    stderr.append(line).append('\n')
                }
            }
        }
        outThread.start()
        errThread.start()

        val code = process.waitFor()
        outThread.join(2000)
        errThread.join(2000)

        return Result(code, stdout.toString().trim(), stderr.toString().trim())
    }
}
