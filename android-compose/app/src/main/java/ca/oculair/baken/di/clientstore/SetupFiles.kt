package ca.oculair.baken.di.clientstore

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Connection bootstrap only. The setup journal and provider checkpoint are siblings. */
class SetupFiles @Inject constructor(@ApplicationContext context: Context) {
    val provider = context.filesDir.resolve("setup-provider")
}
