package dev.lusalhi.lumynoid.app

/**
 * The composer key of a saved chat. A chat made from a draft keeps its draft's key, so the files waiting there stay with it:
 * [promotions] holds every such chat of this run, and [restored] the last one, which the saved state remembers across a
 * restart of the process. A chat that never was a draft uses its own ID.
 */
internal fun composerKeyFor(promotions: Map<String, String>, chatId: String, restored: String?): String =
    promotions[chatId] ?: restored ?: chatId

/**
 * The composer the files of a picker result go to, or null when none may. The picker was opened for [launchedFor]; it may
 * have been opened by an older chat or a draft, and Android may have closed the app behind it. It is used only when it is the
 * open composer or one this run has shown ([openedThisRun]); otherwise the files would land in the wrong chat.
 */
internal fun pickerTarget(launchedFor: String?, open: String, openedThisRun: Set<String>): String? =
    launchedFor?.takeIf { it == open || it in openedThisRun }
