package dev.sudharsana.babbleflow

import android.content.Context

internal fun flavorCloudBackup(context: Context): CloudBackup? = GoogleCloudBackup.get(context)
