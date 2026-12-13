package dev.lusalhi.lumynoid.userland.replay

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * The entry `tools/replay/replay.py run` starts through Gradle. Without `LUMYNOID_REPLAY_DIR` it is skipped, so the normal test
 * run never replays and sends no request. The settings come from the environment (see [ReplayRunConfig]).
 */
class ReplayRun {
    @Test
    fun replay() {
        val config = ReplayRunConfig.fromEnvironment(System::getenv)
        assumeTrue("LUMYNOID_REPLAY_DIR is not set: no replay requested", config != null)
        config!!
        ReplayFolders.requireOutsideRepository(config.resultsDirectory)
        Files.createDirectories(config.resultsDirectory)
        val progress = config.resultsDirectory.resolve("progress.log")
        val (uid, gid) = hostIds()
        val docker = DockerGuest(DockerSettings(config.image, uid, gid))
        ReplayMain.run(config, System::getenv, docker, log = { line ->
            System.err.println("[replay] $line")
            Files.write(progress, (line + "\n").encodeToByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        })
    }
}
