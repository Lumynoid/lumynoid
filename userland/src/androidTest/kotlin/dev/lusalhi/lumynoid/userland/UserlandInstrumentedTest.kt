package dev.lusalhi.lumynoid.userland

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class UserlandInstrumentedTest {
    @Test
    fun approvalDenialThenInstallAndWorkspaceListing() =
        runCheck(UserlandChecks::approvalDenialThenInstallAndWorkspaceListing)

    @Test
    fun alteredArchiveAndCancelledTransferLeaveNoInstallAndCanRetry() =
        runCheck(UserlandChecks::alteredArchiveAndCancelledTransferLeaveNoInstallAndCanRetry)

    @Test
    fun normalExitFailureAndDeadlineReapDescendantsBeforeNextTask() =
        runCheck(UserlandChecks::normalExitFailureAndDeadlineReapDescendantsBeforeNextTask)

    @Test
    fun cancellationAndApprovalReleaseAnActiveTreeBeforeNextTask() =
        runCheck(UserlandChecks::cancellationAndApprovalReleaseAnActiveTreeBeforeNextTask)

    @Test
    fun releaseStopsOtherProcessesWhenOneCleanupFails() =
        runCheck(UserlandChecks::releaseStopsOtherProcessesWhenOneCleanupFails)

    @Test
    fun codingFilesStayInTheActiveWorkspace() =
        runCheck(UserlandChecks::codingFilesStayInTheActiveWorkspace)

    @Test
    fun codingReplaceRequiresCurrentApproval() =
        runCheck(UserlandChecks::codingReplaceRequiresCurrentApproval)

    @Test
    fun codingPublishesHtmlMediaTypes() =
        runCheck(UserlandChecks::codingPublishesHtmlMediaTypes)

    @Test
    fun workspaceDeletionIsScopedAndNeverFollowsLinks() =
        runCheck(UserlandChecks::workspaceDeletionIsScopedAndNeverFollowsLinks)

    @Test
    fun skillWorkingCopyIsReadableAtSkillsAndWritesNeverReachTheApprovedFolder() =
        runCheck { it.skillWorkingCopyIsReadableAtSkillsAndWritesNeverReachTheApprovedFolder() }

    @Test
    fun rootCommandExitStatusIgnoresOtherTracees() =
        runCheck { it.rootCommandExitStatusIgnoresOtherTracees() }

    /** Needs INTERNET: the production package tools fetch jq from deb.debian.org. */
    @Test
    fun sharedPackageInstalledInOneProjectRunsInAnotherUntilRemoved() =
        runCheck { it.sharedPackageInstalledInOneProjectRunsInAnotherUntilRemoved() }

    /** Needs INTERNET: pip and npm fetch from PyPI and registry.npmjs.org, and the runtimes come from deb.debian.org. */
    @Test
    fun languagePackagesStayInTheirWorkspaceOrAreSharedUntilRemoved() =
        runCheck { it.languagePackagesStayInTheirWorkspaceOrAreSharedUntilRemoved() }

    /** Needs INTERNET: the runtimes come from deb.debian.org. */
    @Test
    fun nodeRunsWithOneLibuvWorker() =
        runCheck { it.nodeRunsWithOneLibuvWorker() }

    /** Needs INTERNET: npm fetches express from registry.npmjs.org. */
    @Test
    fun npmInstallTimeWithOneLibuvWorker() =
        runCheck { it.npmInstallTimeWithOneLibuvWorker() }

    @Test
    fun companionDeleteWorkspaceUsesProductionRootsOffline() = runBlocking {
        // Offline cleanup must also work where the arm64 runtime is unavailable.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        UserlandChecks(instrumentation.targetContext, instrumentation.context.assets)
            .companionDeleteWorkspaceUsesProductionRootsOffline()
    }

    @Test
    fun previewReadsAreExistingOnlyBoundedAndWorkspaceScoped() = runBlocking {
        // Offline preview must also work where the arm64 runtime is unavailable.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        UserlandChecks(instrumentation.targetContext, instrumentation.context.assets)
            .previewReadsAreExistingOnlyBoundedAndWorkspaceScoped()
    }

    private fun runCheck(check: suspend (UserlandChecks) -> Unit) = runBlocking {
        assumeTrue("arm64 runtime", "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(UserlandChecks(instrumentation.targetContext, instrumentation.context.assets))
    }
}
