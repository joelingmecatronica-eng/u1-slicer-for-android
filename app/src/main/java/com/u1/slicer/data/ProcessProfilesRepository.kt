package com.u1.slicer.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.processProfilesDataStore by preferencesDataStore(name = "process_profiles_config")

/**
 * Owns bundled and imported process profiles plus the currently active profile.
 * Bundled profiles are seeded once and never overwrite profiles already stored by the user.
 */
class ProcessProfilesRepository(private val context: Context) {

    private val key = stringPreferencesKey(KEY_NAME)

    val config: Flow<ProcessProfilesConfig> = context.processProfilesDataStore.data.map { prefs ->
        val raw = prefs[key]
        if (raw.isNullOrBlank()) ProcessProfilesConfig()
        else runCatching { ProcessProfilesConfig.fromJson(raw) }.getOrDefault(ProcessProfilesConfig())
    }

    val activeProfile: Flow<ProcessProfile?> = config.map { it.active }

    suspend fun add(profile: ProcessProfile) = mutate { applyAdd(it, profile) }
    suspend fun addAll(profiles: List<ProcessProfile>) = mutate { it.copy(profiles = it.profiles + profiles) }
    suspend fun rename(id: String, name: String) = mutate { applyRename(it, id, name) }
    suspend fun delete(id: String) = mutate { applyDelete(it, id) }
    suspend fun setActive(id: String?) = mutate { applySetActive(it, id) }

    /**
     * Installs the profiles shipped in assets once per install. Parsing completes before the
     * DataStore transaction, so a malformed bundled file cannot leave a partial seed behind.
     * Existing profiles and activeId are preserved; no bundled profile is activated implicitly.
     */
    suspend fun ensureBundledProfiles() {
        val files = context.assets.list(BUNDLED_PROCESS_ASSET_DIR)
            .orEmpty()
            .filter { it.endsWith(".json", ignoreCase = true) }
            .sorted()
        if (files.isEmpty()) return

        val bundled = files.flatMap { fileName ->
            val raw = context.assets.open("$BUNDLED_PROCESS_ASSET_DIR/$fileName")
                .bufferedReader().use { it.readText() }
            val parsed = ProcessProfileParser.parse(raw, fileName.substringBeforeLast('.'))
            require(parsed.size == 1) { "Bundled process profile '$fileName' must contain exactly one profile." }
            val stableName = fileName.substringBeforeLast('.')
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
            parsed.mapIndexed { index, profile ->
                profile.copy(
                    id = "bundled_process_${stableName}_${index + 1}",
                    sourceName = profile.sourceName ?: profile.name,
                )
            }
        }

        val seededKey = booleanPreferencesKey(BUNDLED_SEED_KEY)
        context.processProfilesDataStore.edit { prefs ->
            if (prefs[seededKey] == true) return@edit
            val raw = prefs[key]
            val current = if (raw.isNullOrBlank()) ProcessProfilesConfig()
            else runCatching { ProcessProfilesConfig.fromJson(raw) }.getOrDefault(ProcessProfilesConfig())
            val next = mergeBundledProfiles(current, bundled)
            if (next != current || raw.isNullOrBlank()) {
                prefs[key] = ProcessProfilesConfig.toJson(next)
            }
            prefs[seededKey] = true
        }
    }

    /** Overwrite the whole config. Used by backup-import paths. */
    suspend fun replace(cfg: ProcessProfilesConfig) {
        context.processProfilesDataStore.edit { prefs ->
            prefs[key] = ProcessProfilesConfig.toJson(cfg)
        }
    }

    private suspend fun mutate(transform: (ProcessProfilesConfig) -> ProcessProfilesConfig) {
        context.processProfilesDataStore.edit { prefs ->
            val raw = prefs[key]
            val current = if (raw.isNullOrBlank()) ProcessProfilesConfig()
                          else runCatching { ProcessProfilesConfig.fromJson(raw) }.getOrDefault(ProcessProfilesConfig())
            val next = transform(current)
            if (next != current) {
                prefs[key] = ProcessProfilesConfig.toJson(next)
            }
        }
    }

    companion object {
        const val KEY_NAME = "process_profiles_config_json"
        const val BUNDLED_PROCESS_ASSET_DIR = "pocket_snap_profiles/procesos"
        const val BUNDLED_SEED_KEY = "bundled_process_profiles_seeded_v1"

        /** Pure merge helper: retain user data and skip bundled names already present. */
        fun mergeBundledProfiles(
            current: ProcessProfilesConfig,
            bundled: List<ProcessProfile>,
        ): ProcessProfilesConfig {
            val existingIds = current.profiles.mapTo(mutableSetOf()) { it.id }
            val existingNames = current.profiles
                .flatMap { listOfNotNull(it.name, it.sourceName) }
                .mapTo(mutableSetOf()) { normalizeProfileName(it) }
            val additions = bundled.filter { profile ->
                val normalized = normalizeProfileName(profile.name)
                profile.id !in existingIds && normalized !in existingNames &&
                    normalizeProfileName(profile.sourceName.orEmpty()) !in existingNames
            }
            return current.copy(profiles = current.profiles + additions)
        }

        private fun normalizeProfileName(value: String): String =
            value.trim().lowercase().replace(Regex("\\s+"), " ")
        
        fun applyAdd(cfg: ProcessProfilesConfig, p: ProcessProfile): ProcessProfilesConfig {
            val list = cfg.profiles + p
            // Importing or seeding the first profile does NOT auto-activate it.
            return cfg.copy(profiles = list)
        }

        fun applyRename(cfg: ProcessProfilesConfig, id: String, name: String): ProcessProfilesConfig {
            if (name.isBlank()) return cfg
            return cfg.copy(profiles = cfg.profiles.map { p ->
                if (p.id == id) p.copy(name = name.trim()) else p
            })
        }

        fun applyDelete(cfg: ProcessProfilesConfig, id: String): ProcessProfilesConfig {
            val next = cfg.profiles.filterNot { it.id == id }
            val nextActive = if (cfg.activeId == id) null else cfg.activeId
            return ProcessProfilesConfig(profiles = next, activeId = nextActive)
        }

        fun applySetActive(cfg: ProcessProfilesConfig, id: String?): ProcessProfilesConfig {
            if (id == null) return cfg.copy(activeId = null)
            if (cfg.profiles.none { it.id == id }) return cfg
            return cfg.copy(activeId = id)
        }
    }
}
