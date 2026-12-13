package no.haalandent.widget

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.glance.GlanceId
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.GlanceStateDefinition
import java.io.File

/**
 * Som Glance sin PreferencesGlanceStateDefinition (samme fil), men en ødelagt fil (f.eks. etter at
 * telefonen slo seg av midt i en skriving) erstattes med tom tilstand i stedet for at widgeten krasjer
 * med CorruptionException. Widgeten viser da «Trykk for å sette opp».
 * All tilgang til widgettilstand går gjennom denne, så det bare finnes én DataStore per fil.
 */
object TrygtLager : GlanceStateDefinition<Preferences> {
    override suspend fun getDataStore(context: Context, fileKey: String): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        ) { context.preferencesDataStoreFile(fileKey) }

    override fun getLocation(context: Context, fileKey: String): File =
        context.preferencesDataStoreFile(fileKey)
}

suspend fun les(c: Context, id: GlanceId): Preferences = getAppWidgetState(c, TrygtLager, id)

suspend fun endre(c: Context, id: GlanceId, blokk: suspend (MutablePreferences) -> Unit) {
    updateAppWidgetState(c, TrygtLager, id) { p -> p.toMutablePreferences().apply { blokk(this) }.toPreferences() }
}
