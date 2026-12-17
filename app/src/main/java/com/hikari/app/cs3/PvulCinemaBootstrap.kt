// PVUL CINEMA build trigger: keep this source file on the pvul-cinema branch.
package com.hikari.app.cs3

import android.content.Context
import com.hikari.app.HikariApp
import com.hikari.app.data.AppStore
import com.hikari.app.data.Cs3Repo
import com.hikari.app.data.Logs
import com.hikari.app.data.ProviderConfig
import com.hikari.app.data.ProviderType
import com.hikari.app.data.RepoKind
import com.hikari.app.data.Site
import com.hikari.app.data.SourceUrls
import com.hikari.app.net.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.delay

/**
 * First-run defaults for PVUL CINEMA.
 *
 * Website shortcuts and UniversalScraper auto-site providers are separate
 * records. GermanProviders extensions are installed through the native
 * CloudStream .cs3 loader, with the published SHA-256 checked before loading.
 */
object PvulCinemaBootstrap {
    const val GERMAN_REPO_URL =
        "https://raw.githubusercontent.com/ibawova/GermanProviders/master/repo.json"

    private val websiteDefaults = listOf(
        "Movie4K" to "https://movie4k.sx",
        "KinoKiste" to "https://kinokiste.club",
        "MegaKino" to "https://megakino.org",
        "Einschalten" to "https://einschalten.in",
        "Seasonvar" to "https://seasonvar.ru",
        "LordFilm" to "https://lordfilm.homes",
        "Kinogo" to "https://kinogo.online",
    )

    private val germanPluginNames = setOf(
        "EinschaltenIn",
        "FilmFrei24",
        "ARD",
        "ZDF",
        "Arte",
        // Xcine bundles Movie4K and KinoKiste providers; Megakino is
        // the GermanProviders implementation of the Megakino source.
        "Xcine",
        "Megakino",
    )

    private data class PluginEntry(
        val name: String,
        val url: String,
        val hash: String?,
        val iconUrl: String?,
        val language: String?,
    )

    suspend fun seed(context: Context, store: AppStore) {
        removeUnsupportedSources(context, store)
        seedWebsiteShortcuts(context, store)
        seedGermanRepo(store)
        seedUniversalAutoSites(context, store)
        installGermanPlugins(context, store)
    }

    /** One-time migration for installs that already received the earlier test defaults. */
    private suspend fun removeUnsupportedSources(context: Context, store: AppStore) {
        val prefs = context.getSharedPreferences("pvul_cinema_bootstrap", Context.MODE_PRIVATE)
        if (prefs.getBoolean("unsupported_sources_removed_v1", false)) return
        val removedUrls = setOf(
            "https://pornav.net",
            "https://kellerkino.com",
            "https://w1.zona.im",
        )
        store.sites().filter { it.url.trimEnd('/') in removedUrls }
            .forEach { store.removeSite(it.url) }
        val remaining = store.providers().filterNot { provider ->
            val url = provider.url.trimEnd('/')
            val extra = provider.extra.orEmpty()
            val name = provider.name.trim()
            url in removedUrls ||
                name.equals("Pornav", true) ||
                name.equals("KellerKino", true) ||
                name.equals("FlixiTV", true) ||
                extra.contains("kellerkino", true) ||
                extra.contains("flixitv", true) ||
                extra.contains("pornav", true) ||
                extra.contains("w1.zona.im", true)
        }
        store.saveProviders(remaining)
        prefs.edit().putBoolean("unsupported_sources_removed_v1", true).apply()
        Logs.log("PVUL CINEMA", "removed unsupported Pornav, KellerKino, Zona and FlixiTV sources")
    }

    private suspend fun seedWebsiteShortcuts(context: Context, store: AppStore) {
        val prefs = context.getSharedPreferences("pvul_cinema_bootstrap", Context.MODE_PRIVATE)
        if (prefs.getBoolean("websites_seeded_v1", false)) return
        val current = store.sites().map { it.url.trimEnd('/') }.toSet()
        websiteDefaults.filterNot { (_, url) -> url.trimEnd('/') in current }
            .forEach { (name, url) -> store.addSite(Site(name, url)) }
        prefs.edit().putBoolean("websites_seeded_v1", true).apply()
        Logs.log("PVUL CINEMA", "seeded ${websiteDefaults.size} website shortcuts")
    }

    private suspend fun seedGermanRepo(store: AppStore) {
        val repo = Cs3Repo(
            url = GERMAN_REPO_URL,
            name = "German Providers",
            description = "German-language CloudStream providers",
            kind = RepoKind.CS3,
        )
        store.seedCs3Repo(repo)
    }

    /**
     * UniversalScraper's auto-site mode is deliberately a separate provider
     * type from Websites shortcuts and CloudStream plugins. It performs generic
     * page/card/search/stream discovery without pretending a site-specific
     * selector JSON has been validated.
     */
    private suspend fun seedUniversalAutoSites(context: Context, store: AppStore) {
        val prefs = context.getSharedPreferences("pvul_cinema_bootstrap", Context.MODE_PRIVATE)
        if (prefs.getBoolean("universal_sites_seeded_v1", false)) return
        val existing = store.providers().map { it.id }.toMutableSet()
        for ((name, rawUrl) in websiteDefaults) {
            val base = rawUrl.trimEnd('/')
            val hash = base.hashCode().toLong().let { if (it < 0L) -it else it }
            val id = "uni|auto|$hash"
            if (id in existing) continue
            val config = JSONObject().apply {
                put("autoSite", true)
                put("name", name)
                put("baseUrl", base)
                put("renderHome", false)
            }.toString()
            store.addProvider(
                ProviderConfig(
                    id = id,
                    name = name,
                    type = ProviderType.UNIVERSAL,
                    url = base,
                    extra = config,
                    nsfw = false,
                )
            )
            existing.add(id)
        }
        prefs.edit().putBoolean("universal_sites_seeded_v1", true).apply()
        Logs.log("PVUL CINEMA", "seeded UniversalScraper auto-site providers")
    }

    private suspend fun installGermanPlugins(context: Context, store: AppStore) {
        // CloudStream plugins may consult the current Activity during load().
        // Wait once here instead of making each of the seven plugin loads wait
        // independently inside Cs3PluginManager.
        val activityDeadline = System.currentTimeMillis() + 15_000L
        while (HikariApp.mainActivity == null && System.currentTimeMillis() < activityDeadline) {
            delay(200L)
        }

        val installed = store.providers()
        val missing = germanPluginNames.filter { name ->
            installed.none { it.type == ProviderType.CS3 && it.name.equals(name, true) }
        }
        if (missing.isEmpty()) {
            Logs.log("PVUL CINEMA", "GermanProviders: all selected plugins already installed")
            return
        }

        val repoText = Http.fetchStringRobust(GERMAN_REPO_URL, readTimeoutSec = 25).getOrElse {
            Logs.logError("PVUL CINEMA", "Could not read GermanProviders repo.json", it)
            return
        }
        val pluginLists = runCatching {
            JSONObject(repoText).optJSONArray("pluginLists") ?: JSONArray()
        }.getOrElse {
            Logs.logError("PVUL CINEMA", "GermanProviders repo.json is invalid", it)
            return
        }

        val entries = LinkedHashMap<String, PluginEntry>()
        for (i in 0 until pluginLists.length()) {
            val listUrl = pluginLists.optString(i).trim()
            if (listUrl.isBlank()) continue
            val listText = Http.fetchStringRobust(listUrl, readTimeoutSec = 35).getOrNull() ?: continue
            val array = runCatching { JSONArray(listText) }.getOrNull() ?: continue
            for (j in 0 until array.length()) {
                val item = array.optJSONObject(j) ?: continue
                val name = item.optString("internalName").ifBlank { item.optString("name") }.trim()
                if (name !in germanPluginNames) continue
                val url = item.optString("url").trim()
                if (!url.startsWith("https://")) continue
                entries[name] = PluginEntry(
                    name = name,
                    url = url,
                    hash = item.optString("fileHash").ifBlank { null },
                    iconUrl = item.optString("iconUrl").ifBlank { null },
                    language = item.optString("language").ifBlank { null },
                )
            }
        }

        for (name in missing) {
            val entry = entries[name]
            if (entry == null) {
                Logs.log("PVUL CINEMA", "GermanProviders: $name not present in the published plugin index")
                continue
            }
            val alreadyInstalled = store.providers().any { config ->
                config.type == ProviderType.CS3 &&
                    SourceUrls.anyKeyIn(config.extra.orEmpty(), setOf(entry.url))
            }
            if (alreadyInstalled) continue
            runCatching { installCs3(context, store, entry) }
                .onSuccess { count ->
                    Logs.log("PVUL CINEMA", "GermanProviders: installed ${entry.name} ($count providers)")
                }
                .onFailure { error ->
                    Logs.logError("PVUL CINEMA", "GermanProviders: failed to install ${entry.name}", error)
                }
        }
    }

    private suspend fun installCs3(context: Context, store: AppStore, plugin: PluginEntry): Int {
        val bytes = Http.fetchBytesCancellable(
            plugin.url,
            readTimeoutSec = 60,
            callTimeoutSec = 90,
        ) ?: error("Download timed out for ${plugin.name}")
        require(bytes.isNotEmpty() && bytes.size <= 10 * 1024 * 1024) {
            "Invalid .cs3 size for ${plugin.name}"
        }

        plugin.hash?.takeIf { it.startsWith("sha256-") }?.let { expected ->
            val actual = sha256(bytes)
            require(actual.equals(expected.removePrefix("sha256-"), true)) {
                "SHA-256 mismatch for ${plugin.name}"
            }
        }

        val base = plugin.name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val sourceStamp = sha1(SourceUrls.canonical(plugin.url)).take(8)
        val fileName = "$base-$sourceStamp.cs3"
        val dir = File(context.filesDir, "cs3").apply { mkdirs() }
        val target = File(dir, fileName)
        val temp = File(dir, "$fileName.tmp")
        temp.setWritable(true)
        temp.writeBytes(bytes)

        val trialApis = Cs3PluginManager.reload(context, temp)
        if (trialApis.isEmpty()) {
            temp.delete()
            error(
                Cs3PluginManager.lastError?.take(500)
                    ?: "No CloudStream providers registered by ${plugin.name}"
            )
        }

        target.setWritable(true)
        var committed = temp.renameTo(target)
        if (!committed) {
            target.delete()
            committed = temp.renameTo(target)
        }
        temp.delete()
        require(committed) { "Could not save ${plugin.name} into app storage" }
        target.setWritable(true)

        val apis = Cs3PluginManager.reload(context, target)
        require(apis.isNotEmpty()) {
            Cs3PluginManager.lastError?.take(500)
                ?: "Could not activate ${plugin.name} after installation"
        }

        var added = 0
        apis.forEachIndexed { index, api ->
            val isManga = Cs3MangaProvider.isMangaApi(api)
            val id = (if (isManga) Cs3MangaProvider.MANGA_PREFIX else "cs3|") +
                target.name.hashCode() + "|" + index
            store.addProvider(
                ProviderConfig(
                    id = id,
                    name = api.name.ifBlank { plugin.name },
                    type = if (isManga) ProviderType.MANGA else ProviderType.CS3,
                    url = target.absolutePath,
                    iconUrl = plugin.iconUrl,
                    extra = plugin.url,
                    lang = runCatching { api.lang }.getOrNull()?.trim()
                        ?.takeIf { it.isNotBlank() } ?: plugin.language,
                )
            )
            added++
        }
        runCatching { com.hikari.app.data.MetaCache.bumpEpisodesEpoch() }
        return added
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha1(value: String): String =
        MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
