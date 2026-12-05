package com.tianshangfei.mobileuse.core

/** A null observed label means Android withheld clipboard metadata, not that the clip changed. */
fun shouldClearTemporaryClipboard(temporaryLabel: String?, observedLabel: String?): Boolean =
    temporaryLabel != null && (observedLabel == null || temporaryLabel == observedLabel)
