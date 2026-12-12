package com.hqtranslate.app.data

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.core.ScanZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ReaderAppProfile(
    val packageName: String,
    val displayName: String,
    val readingMode: ReadingModePreference,
    val scanZone: ScanZone,
    val activeComicTitle: String = "Geral"
)

/**
 * Ideia 9: Perfis automáticos por aplicativo leitor (Tachiyomi, Mihon, Kotatsu, Webtoon, Tapas, navegadores).
 * Detecta o leitor em primeiro plano via UsageStatsManager (quando autorizado) e persiste
 * modo de leitura, zona de recorte e glossário ativo por aplicativo.
 */
class ReaderProfileRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _profiles = MutableStateFlow(loadProfiles())
    val profiles: StateFlow<List<ReaderAppProfile>> = _profiles.asStateFlow()

    fun hasUsageStatsPermission(): Boolean {
        return runCatching {
            val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    appContext.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    appContext.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    fun detectForegroundReaderPackage(): String? {
        if (!hasUsageStatsPermission()) return null
        return runCatching {
            val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return null
            val now = System.currentTimeMillis()
            val windowStart = now - USAGE_LOOKBACK_MS

            var latestPkg: String? = null
            var latestTs = -1L

            val events = usm.queryEvents(windowStart, now)
            if (events != null) {
                val event = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    val isForeground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                    } else {
                        @Suppress("DEPRECATION")
                        event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                    }
                    if (isForeground) {
                        val pkg = event.packageName
                        if (!pkg.isNullOrBlank() && !isIgnoredPackage(pkg) && event.timeStamp >= latestTs) {
                            latestTs = event.timeStamp
                            latestPkg = pkg
                        }
                    }
                }
            }

            if (latestPkg != null) {
                return@runCatching latestPkg
            }

            // Fallback when the reader stayed in foreground longer than the 15s event window
            val statsWindowStart = now - USAGE_STATS_FALLBACK_LOOKBACK_MS
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, statsWindowStart, now)
            stats
                ?.asSequence()
                ?.filter { !it.packageName.isNullOrBlank() && !isIgnoredPackage(it.packageName) && it.lastTimeUsed > 0L }
                ?.maxByOrNull { it.lastTimeUsed }
                ?.packageName
        }.getOrNull()
    }

    fun getOrCreateDefaultProfile(packageName: String): ReaderAppProfile {
        val cleanPkg = packageName.trim()
        synchronized(lock) {
            _profiles.value.firstOrNull { it.packageName == cleanPkg }?.let { return it }

            val seeded = DEFAULT_SEED_PROFILES.firstOrNull { it.packageName == cleanPkg }
            val created = seeded ?: ReaderAppProfile(
                packageName = cleanPkg,
                displayName = resolveDisplayName(cleanPkg),
                readingMode = ReadingModePreference.AUTO,
                scanZone = ScanZone.FULL,
                activeComicTitle = "Geral"
            )
            saveProfileLocked(created)
            return created
        }
    }

    fun saveProfile(profile: ReaderAppProfile) {
        synchronized(lock) {
            saveProfileLocked(profile)
        }
    }

    private fun saveProfileLocked(profile: ReaderAppProfile) {
        val current = _profiles.value.toMutableList()
        val idx = current.indexOfFirst { it.packageName == profile.packageName }
        if (idx >= 0) {
            current[idx] = profile
        } else {
            current.add(profile)
        }
        persistLocked(current)
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        return pkg == OWN_PACKAGE || pkg == appContext.packageName || pkg == SYSTEM_UI_PACKAGE
    }

    private fun resolveDisplayName(packageName: String): String {
        val pmLabel = runCatching {
            val pm = appContext.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (!pmLabel.isNullOrBlank()) return pmLabel

        val lastSegment = packageName.substringAfterLast('.').ifBlank { packageName }
        return lastSegment.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    private fun loadProfiles(): List<ReaderAppProfile> {
        val raw = prefs.getString(KEY_PROFILES_JSON, null)
        val saved = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val pkg = obj.optString("pkg", "")
                        if (pkg.isBlank()) continue
                        val name = obj.optString("name", pkg)
                        val mode = runCatching {
                            ReadingModePreference.valueOf(obj.optString("mode", ReadingModePreference.AUTO.name))
                        }.getOrDefault(ReadingModePreference.AUTO)
                        val zone = runCatching {
                            ScanZone.valueOf(obj.optString("zone", ScanZone.FULL.name))
                        }.getOrDefault(ScanZone.FULL)
                        val comic = obj.optString("comic", "Geral").ifBlank { "Geral" }
                        add(
                            ReaderAppProfile(
                                packageName = pkg,
                                displayName = name,
                                readingMode = mode,
                                scanZone = zone,
                                activeComicTitle = comic
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

        // Pre-seed smart defaults for popular readers if not saved yet, and migrate legacy cropped defaults once
        val needsFullZoneMigration = !prefs.getBoolean(KEY_MIGRATED_FULL_ZONE_V2, false)
        var migratedZone = false
        val byPkg = LinkedHashMap<String, ReaderAppProfile>()
        for (profile in saved) {
            val legacyDefault = LEGACY_CROPPED_DEFAULT_ZONES[profile.packageName]
            val updated = if (needsFullZoneMigration && legacyDefault != null && profile.scanZone == legacyDefault) {
                migratedZone = true
                profile.copy(scanZone = ScanZone.FULL)
            } else {
                profile
            }
            byPkg[updated.packageName] = updated
        }
        var addedSeed = false
        for (seed in DEFAULT_SEED_PROFILES) {
            if (!byPkg.containsKey(seed.packageName)) {
                byPkg[seed.packageName] = seed
                addedSeed = true
            }
        }
        val merged = byPkg.values.toList()
        if (raw.isNullOrBlank() || addedSeed || migratedZone) {
            persistToPrefs(merged)
        }
        if (needsFullZoneMigration) {
            prefs.edit().putBoolean(KEY_MIGRATED_FULL_ZONE_V2, true).apply()
        }
        return merged
    }

    private fun persistLocked(list: List<ReaderAppProfile>) {
        _profiles.value = list
        persistToPrefs(list)
    }

    private fun persistToPrefs(list: List<ReaderAppProfile>) {
        val arr = JSONArray()
        for (profile in list) {
            arr.put(
                JSONObject().apply {
                    put("pkg", profile.packageName)
                    put("name", profile.displayName)
                    put("mode", profile.readingMode.name)
                    put("zone", profile.scanZone.name)
                    put("comic", profile.activeComicTitle)
                }
            )
        }
        prefs.edit().putString(KEY_PROFILES_JSON, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "hqtranslate_reader_profiles"
        private const val KEY_PROFILES_JSON = "reader_profiles_v1"
        private const val KEY_MIGRATED_FULL_ZONE_V2 = "migrated_full_zone_v2"
        private const val USAGE_LOOKBACK_MS = 15_000L
        private const val USAGE_STATS_FALLBACK_LOOKBACK_MS = 6L * 60L * 60L * 1000L
        private const val OWN_PACKAGE = "com.hqtranslate.app"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        private val LEGACY_CROPPED_DEFAULT_ZONES = mapOf(
            "com.naver.linewebtoon" to ScanZone.TOP_HALF,
            "com.tapastic" to ScanZone.TOP_HALF,
            "com.android.chrome" to ScanZone.CENTER,
            "org.mozilla.firefox" to ScanZone.CENTER,
            "com.brave.browser" to ScanZone.CENTER
        )

        private val DEFAULT_SEED_PROFILES = listOf(
            ReaderAppProfile(
                packageName = "eu.kanade.tachiyomi",
                displayName = "Tachiyomi",
                readingMode = ReadingModePreference.MANGA_RTL,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "app.mihon",
                displayName = "Mihon",
                readingMode = ReadingModePreference.MANGA_RTL,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "org.koitharu.kotatsu",
                displayName = "Kotatsu",
                readingMode = ReadingModePreference.MANGA_RTL,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "com.naver.linewebtoon",
                displayName = "WEBTOON",
                readingMode = ReadingModePreference.WESTERN_LTR,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "com.tapastic",
                displayName = "Tapas",
                readingMode = ReadingModePreference.WESTERN_LTR,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "com.android.chrome",
                displayName = "Chrome",
                readingMode = ReadingModePreference.AUTO,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "org.mozilla.firefox",
                displayName = "Firefox",
                readingMode = ReadingModePreference.AUTO,
                scanZone = ScanZone.FULL
            ),
            ReaderAppProfile(
                packageName = "com.brave.browser",
                displayName = "Brave",
                readingMode = ReadingModePreference.AUTO,
                scanZone = ScanZone.FULL
            )
        )
    }
}
