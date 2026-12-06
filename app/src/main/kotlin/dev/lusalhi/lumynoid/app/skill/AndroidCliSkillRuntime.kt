package dev.lusalhi.lumynoid.app.skill

import android.content.Context
import dev.lusalhi.lumynoid.core.CliSkillInvocation
import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.CliSkillRuntime
import dev.lusalhi.lumynoid.core.FinancialSkillPolicy
import dev.lusalhi.lumynoid.core.SkillAccounts
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.userland.skill.IsolatedSkillWorker
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal class AndroidCliSkillRuntime(
    context: Context,
    override val financialSkills: Map<String, FinancialSkillPolicy> = emptyMap(),
    override val accounts: SkillAccounts? = null,
) : CliSkillRuntime {
    private val worker = IsolatedSkillWorker(context)
    override val available: Boolean get() = worker.supported

    override suspend fun verifyInstall(packageRevision: CliSkillPackage) {
        val result = worker.install(packageRevision.openArchive(), packageRevision.packageName, packageRevision.entrypoint)
        if (result.exitCode != 0) throw IOException("Offline npm install failed")
    }

    override suspend fun run(invocation: CliSkillInvocation): ToolOutcome {
        val policy = if (invocation.publicInternet) SkillEgressPolicy.Public else SkillEgressPolicy.Offline
        return SkillEgress(policy).use { broker ->
            val revision = invocation.packageRevision
            val result = try {
                worker.run(revision.openArchive(), revision.packageName, revision.entrypoint,
                    invocation.args, invocation.input?.open(), broker::exchange, invocation::requireUnexpired)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return@use ToolOutcome("The isolated skill worker did not complete.", succeeded = false)
            }
            ToolOutcome(result.output, exitCode = result.exitCode,
                truncationHint = TruncationHint.TEXT, succeeded = result.exitCode == 0)
        }
    }
}
