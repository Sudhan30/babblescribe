package dev.sudharsana.babbleflow

import android.content.Context

/** The GitHub build has no Google account backup: no Play services code is in this flavor, and the section never appears. */
@Suppress("UNUSED_PARAMETER")
internal fun flavorCloudBackup(context: Context): CloudBackup? = null
