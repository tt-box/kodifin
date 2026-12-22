package io.github.ttbox.kodifin.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * Appareils enregistrés et réglages locaux (stockage privé de l'application, exclu des sauvegardes).
 * Aucun secret n'y est écrit en clair :
 * - mot de passe Kodi (authentification Basic, exigé à chaque requête) : chiffré par [SecretStore] ;
 * - mot de passe Jellyfin/Emby : gardé en mémoire seulement, jusqu'à l'obtention du jeton ;
 * - jetons d'appareil (Jellyfin/Emby, Plex : extra `token`) : chiffrés sous `token_enc`
 *   ([DeviceSecrets.ENCRYPTED_TOKEN]), l'identifiant d'utilisateur restant en clair ;
 * - jeton du compte Plex lié : chiffré sous `plex_token_enc`.
 * Les secrets en clair hérités d'une version antérieure sont migrés à la première lecture.
 * Le déchiffrement n'a lieu qu'à la création du contrôleur ([DeviceSecrets.reveal]).
 */
class DeviceRepository(
    private val store: DataStore<Preferences>,
    private val secrets: SecretStore,
    /** Dispatcher des appels au Keystore (binder) : jamais le thread principal. */
    private val keystoreDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Mots de passe Jellyfin/Emby en attente de la première connexion réussie (jamais écrits). */
    private val transientPasswords = ConcurrentHashMap<String, String>()

    /** Lecture tolérante aux erreurs d'entrée/sortie (les autres erreurs restent visibles). */
    private val data: Flow<Preferences> = store.data.catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }

    val saved: Flow<List<Device>> = data.map(::devicesOf).distinctUntilChanged()

    /**
     * `null` si le fichier est illisible : contrairement à [saved], un échec de lecture n'y passe
     * pas pour une liste vide (que les widgets prendraient pour « appareils supprimés »).
     */
    val savedOrUnreadable: Flow<List<Device>?> = store.data
        .map<Preferences, List<Device>?>(::devicesOf)
        .catch { e -> if (e is IOException) emit(null) else throw e }
        .distinctUntilChanged()

    private suspend fun devicesOf(prefs: Preferences): List<Device> {
        val raw = prefs[DEVICES]
        if (prefs[PLEX_TOKEN] != null) migratePlexToken()
        return if (DeviceCodec.anyValid(raw, DeviceSecrets::hasPlainSecrets)) migratePlainSecrets(raw) else DeviceCodec.decode(raw)
    }

    /** Pour Jellyfin/Emby, le mot de passe saisi (en mémoire) y est rattaché jusqu'à la première connexion. */
    suspend fun get(id: String): Device? {
        val device = saved.first().firstOrNull { it.id == id } ?: return null
        val password = transientPasswords[id] ?: return device
        return device.copy(extras = device.extras + (DeviceSecrets.PASSWORD to password))
    }

    /**
     * [password] prime sur un extra `password` de [device] et n'est jamais écrit en clair. Pour
     * Jellyfin/Emby, enregistrer sans mot de passe (jeton obtenu) oublie celui gardé en mémoire.
     */
    suspend fun save(device: Device, password: String? = null) {
        val plain = password ?: device.extras[DeviceSecrets.PASSWORD]
        // Version enregistrée : un jeton inchangé garde son chiffré (pas de réécriture à chaque connexion).
        val previous = if (DeviceSecrets.hasPlainToken(device)) saved.first().firstOrNull { it.id == device.id } else null
        // Chiffrement hors transaction : en cas d'échec, rien n'est écrit (et surtout pas en clair).
        val stored = DeviceSecrets.forStorage(device, plain, secrets, previous)
        store.edit { prefs -> prefs.updateDevices { raw -> DeviceCodec.upsert(raw, stored) } }
        if (DeviceSecrets.isTransient(device.kind)) {
            if (plain.isNullOrEmpty()) transientPasswords.remove(device.id) else transientPasswords[device.id] = plain
        }
    }

    /** Suit le port des appareils retrouvés à la même IP ([DeviceRelocation.withCurrentPort]). */
    suspend fun followPorts(found: List<Device>) {
        fun current(device: Device) = found.firstNotNullOfOrNull { DeviceRelocation.withCurrentPort(device, it) } ?: device
        // Appelé à chaque relevé de la découverte : aucune écriture si rien ne change.
        if (saved.first().all { current(it) == it }) return
        store.edit { prefs -> prefs.updateDevices { raw -> DeviceCodec.mapValid(raw, ::current) } }
    }

    /**
     * Adopte la nouvelle IP de [found], sur choix de l'utilisateur ; faux si ce n'est pas un appareil
     * enregistré qui a changé d'adresse ([DeviceRelocation.hasMoved]).
     */
    suspend fun relocate(found: Device): Boolean {
        if (saved.first().none { DeviceRelocation.hasMoved(it, found) }) return false
        store.edit { prefs ->
            prefs.updateDevices { raw ->
                DeviceCodec.mapValid(raw) { if (DeviceRelocation.hasMoved(it, found)) DeviceRelocation.at(it, found) else it }
            }
        }
        return true
    }

    /** Y compris une entrée illisible portant le même identifiant. */
    suspend fun delete(id: String) {
        store.edit { prefs -> prefs.updateDevices { raw -> DeviceCodec.remove(raw, id) } }
        transientPasswords.remove(id)
    }

    /** Seule une valeur restée identique est retirée, pour ne pas effacer un mot de passe ressaisi entre-temps. */
    suspend fun dropUnreadableSecrets(id: String, unreadable: Map<String, String>) {
        if (unreadable.isEmpty()) return
        store.edit { prefs ->
            prefs.updateDevices { raw ->
                DeviceCodec.mapValid(raw) { if (it.id == id) DeviceSecrets.withoutUnreadable(it, unreadable) else it }
            }
        }
    }

    /**
     * Comme [get], mais purge d'abord les secrets devenus illisibles : le formulaire n'affiche pas
     * un mot de passe « enregistré » inutilisable.
     */
    suspend fun getForEdit(id: String): EditableDevice? {
        val device = get(id) ?: return null
        // Appelé depuis l'écran (thread principal) : le déchiffrement passe par le binder du Keystore.
        val unreadable = withContext(keystoreDispatcher) { DeviceSecrets.unreadable(device, secrets) }
        if (unreadable.isEmpty()) return EditableDevice(device, secretLost = false)
        runCatching { dropUnreadableSecrets(id, unreadable) }.onFailure { if (it is CancellationException) throw it }
        return EditableDevice(DeviceSecrets.withoutUnreadable(device, unreadable), secretLost = true)
    }

    /**
     * DeviceId Jellyfin/Emby et client Plex, jamais transmis ailleurs. Une seule transaction DataStore :
     * deux appels simultanés obtiennent la même valeur.
     */
    suspend fun installationId(): String {
        data.first()[INSTALLATION_ID]?.let { return it }
        val prefs = store.edit { if (it[INSTALLATION_ID] == null) it[INSTALLATION_ID] = UUID.randomUUID().toString() }
        return checkNotNull(prefs[INSTALLATION_ID])
    }

    /** Aucun mot de passe, chiffré ou non, ni jeton. */
    suspend fun exportDevices(ids: Collection<String>? = null, prettyPrint: Boolean = false): String {
        val devices = saved.first().filter { ids == null || it.id in ids }
        return DeviceExport.encode(devices, prettyPrint)
    }

    /** Fusion par identifiant en une transaction ; [InvalidExportException] si le document est refusé en bloc (rien n'est écrit). */
    suspend fun importDevices(text: String, policy: ImportPolicy): ImportReport {
        val decoded = DeviceExport.decode(QrPayload.decode(text))
        var report = ImportReport(invalid = decoded.invalid)
        store.edit { prefs ->
            prefs.updateDevices { raw ->
                val plan = DeviceExport.merge(DeviceCodec.decode(raw), decoded, policy)
                report = plan.report
                plan.toSave.fold(raw ?: "[]") { acc, device -> DeviceCodec.upsert(acc, device) }
            }
        }
        return report
    }

    val plexLinked: Flow<Boolean> = data.map { prefs ->
        if (prefs[PLEX_TOKEN] != null) migratePlexToken()
        prefs[PLEX_TOKEN] != null || prefs[PLEX_TOKEN_ENCRYPTED] != null
    }.distinctUntilChanged()

    /** CHIFFRÉ : seule la fabrique de contrôleurs le déchiffre. Un jeton en clair hérité est d'abord migré. */
    suspend fun sealedPlexToken(): String? {
        val prefs = data.first()
        val legacy = prefs[PLEX_TOKEN] ?: return prefs[PLEX_TOKEN_ENCRYPTED]
        return migratePlexToken() ?: runCatching { secrets.encrypt(legacy) }.getOrNull()
    }

    suspend fun setPlexToken(token: String?) {
        // Chiffrement hors transaction : en cas d'échec, rien n'est écrit (et surtout pas en clair).
        val sealed = token?.let(secrets::encrypt)
        store.edit {
            it.remove(PLEX_TOKEN)
            if (sealed == null) it.remove(PLEX_TOKEN_ENCRYPTED) else it[PLEX_TOKEN_ENCRYPTED] = sealed
        }
    }

    /**
     * Renvoie le chiffré écrit, ou `null` en cas d'échec (nouvel essai à la lecture suivante) ; si le
     * chiffrement est impossible, le jeton est retiré plutôt que laissé en clair (compte à relier).
     */
    private suspend fun migratePlexToken(): String? = try {
        val legacy = data.first()[PLEX_TOKEN]
        val sealed = legacy?.let { runCatching { secrets.encrypt(it) }.getOrNull() }
        val prefs = store.edit { p ->
            if (p[PLEX_TOKEN] == legacy) {
                p.remove(PLEX_TOKEN)
                if (sealed != null) p[PLEX_TOKEN_ENCRYPTED] = sealed
            }
        }
        prefs[PLEX_TOKEN_ENCRYPTED]
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        null
    }

    /**
     * Mots de passe chiffrés (Kodi) ou gardés en mémoire (Jellyfin/Emby), jetons chiffrés. Si l'écriture
     * échoue, la liste migrée en mémoire est renvoyée ; nouvel essai à la lecture suivante.
     */
    private suspend fun migratePlainSecrets(raw: String?): List<Device> = try {
        val prefs = store.edit { p -> p.updateDevices { current -> DeviceCodec.mapValid(current, ::migrate) } }
        DeviceCodec.decode(prefs[DEVICES])
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        DeviceCodec.decode(raw).map(::migrate)
    }

    private fun migrate(device: Device): Device {
        if (!DeviceSecrets.hasPlainSecrets(device)) return device
        val plain = device.extras[DeviceSecrets.PASSWORD]
        if (DeviceSecrets.isTransient(device.kind) && !plain.isNullOrEmpty()) transientPasswords.putIfAbsent(device.id, plain)
        return try {
            DeviceSecrets.forStorage(device, plain, secrets)
        } catch (_: Exception) {
            // Chiffrement impossible : les secrets sont retirés plutôt que laissés en clair.
            device.copy(extras = device.extras - DeviceSecrets.SECRET_KEYS)
        }
    }

    /**
     * Une liste illisible n'est pas écrasée silencieusement : elle est mise de côté sous une clé de
     * secours (la première est conservée), puis on repart d'une liste vide.
     */
    private fun MutablePreferences.updateDevices(op: (String?) -> String) {
        val raw = this[DEVICES]
        val usable = if (DeviceCodec.isReadable(raw)) {
            raw
        } else {
            if (this[DEVICES_UNREADABLE] == null) this[DEVICES_UNREADABLE] = checkNotNull(raw)
            null
        }
        this[DEVICES] = op(usable)
    }

    companion object {
        internal val DEVICES = stringPreferencesKey("devices")
        internal val DEVICES_UNREADABLE = stringPreferencesKey("devices_unreadable")
        private val INSTALLATION_ID = stringPreferencesKey("installation_id")
        /** Jeton du compte Plex en clair (versions antérieures) : migré vers [PLEX_TOKEN_ENCRYPTED]. */
        internal val PLEX_TOKEN = stringPreferencesKey("plex_token")
        internal val PLEX_TOKEN_ENCRYPTED = stringPreferencesKey("plex_token_enc")

        /** Repart d'un état vide plutôt que lever une CorruptionException à chaque lecture (blocage au démarrage). */
        fun corruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { emptyPreferences() }

        /** Un seul par fichier et par processus. */
        fun createStore(
            scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            produceFile: () -> File,
        ): DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = corruptionHandler(),
            scope = scope,
            produceFile = produceFile,
        )
    }

    /**
     * Relit l'appareil DANS la transaction : une modification faite entre-temps (nom, options) est
     * conservée. Si sa cible a changé depuis [connected], aucun secret n'est fusionné : le jeton de
     * l'ancien serveur ne doit jamais être rattaché au nouveau. Sans effet si l'appareil n'est plus enregistré.
     */
    suspend fun mergeExtras(connected: Device, changed: Map<String, String>, removed: Set<String>) {
        val id = connected.id
        val base = connected.copy(extras = connected.extras - DeviceSecrets.PASSWORD)
        val candidate = base.copy(extras = base.extras - removed + changed)
        // Chiffrement hors transaction : en cas d'échec, rien n'est écrit (et surtout pas en clair).
        val stored = DeviceSecrets.forStorage(candidate, changed[DeviceSecrets.PASSWORD], secrets, base).extras
        val set = stored.filter { (key, value) -> base.extras[key] != value }
        val unset = base.extras.keys - stored.keys
        var sameTarget = false
        if (set.isNotEmpty() || unset.isNotEmpty() || DeviceSecrets.PASSWORD in changed) {
            store.edit { prefs ->
                prefs.updateDevices { raw ->
                    DeviceCodec.mapValid(raw) { current ->
                        if (current.id != id) return@mapValid current
                        sameTarget = DeviceSecrets.sameTarget(current, connected)
                        if (sameTarget) {
                            current.copy(extras = current.extras - unset + set)
                        } else {
                            // Cible modifiée pendant la connexion : seuls les extras non secrets suivent.
                            val keep = { key: String -> key !in DeviceSecrets.SECRET_KEYS }
                            current.copy(extras = current.extras - unset.filter(keep).toSet() + set.filterKeys(keep))
                        }
                    }
                }
            }
        }
        if (DeviceSecrets.isTransient(connected.kind) && (DeviceSecrets.PASSWORD in removed || DeviceSecrets.PASSWORD in changed)) {
            val plain = changed[DeviceSecrets.PASSWORD]
            if (plain.isNullOrEmpty()) transientPasswords.remove(id) else if (sameTarget) transientPasswords[id] = plain
        }
    }
}

internal object DeviceSecrets {
    const val PASSWORD = "password"
    const val ENCRYPTED_PASSWORD = "password_enc"

    /** Types dont le mot de passe est conservé (chiffré) : Kodi (HTTP Basic), AirPlay (Digest). */
    val STORED_PASSWORD_KINDS = setOf(DeviceKind.KODI, DeviceKind.AIRPLAY)

    /**
     * Jeton d'appareil : Jellyfin/Emby (`MediaServerController.EXTRA_TOKEN`) et Plex
     * (`PlexController.EXTRA_TOKEN`, jeton propre à l'appareil) partagent la clé `token`.
     */
    const val TOKEN = "token"

    const val ENCRYPTED_TOKEN = "token_enc"

    /** Seule la forme chiffrée est enregistrée. */
    val TOKENS = mapOf(TOKEN to ENCRYPTED_TOKEN)

    private val SEALED = TOKENS + (PASSWORD to ENCRYPTED_PASSWORD)

    val SECRET_KEYS = setOf(PASSWORD, ENCRYPTED_PASSWORD) + TOKENS.keys + TOKENS.values

    /** Mot de passe gardé seulement en mémoire, le temps d'obtenir un jeton. */
    fun isTransient(kind: DeviceKind) = kind == DeviceKind.JELLYFIN || kind == DeviceKind.EMBY

    fun hasPlainToken(device: Device): Boolean = TOKENS.keys.any { it in device.extras }

    /**
     * Même hôte, port, schéma ET même mode TLS (non vérifié, empreinte) : un secret obtenu pour une
     * cible ne doit jamais partir vers un certificat qui n'est plus celui auquel il était destiné.
     */
    fun sameTarget(a: Device, b: Device): Boolean =
        a.host.equals(b.host, ignoreCase = true) && a.port == b.port &&
            TARGET_KEYS.all { a.extras[it] == b.extras[it] }

    /** Lues sans dépendre du formulaire : `DeviceOptions.SCHEME` (absent = HTTP), `TLS_INSECURE`, `TLS_PIN`. */
    private val TARGET_KEYS = listOf("scheme", "tls_insecure", "tls_pin")

    fun hasPlainSecrets(device: Device): Boolean = PASSWORD in device.extras || hasPlainToken(device)

    fun hasToken(device: Device): Boolean = TOKENS.any { (plain, sealed) -> plain in device.extras || sealed in device.extras }

    /**
     * Jamais d'extra `password` ni de jeton en clair. [plain] `null` : inchangé ; vide : effacé. Un jeton
     * identique à celui de [previous] reprend son chiffré. Lève une exception si le chiffrement échoue.
     */
    fun forStorage(device: Device, plain: String?, secrets: SecretStore, previous: Device? = null): Device {
        val extras = device.extras - PASSWORD
        val withPassword = when {
            plain == null -> extras
            device.kind in STORED_PASSWORD_KINDS && plain.isNotEmpty() -> extras + (ENCRYPTED_PASSWORD to secrets.encrypt(plain))
            else -> extras - ENCRYPTED_PASSWORD
        }
        return device.copy(extras = sealTokens(withPassword, secrets, previous))
    }

    private fun sealTokens(extras: Map<String, String>, secrets: SecretStore, previous: Device?): Map<String, String> {
        var out = extras
        for ((key, sealedKey) in TOKENS) {
            val token = extras[key] ?: continue
            out = out - key - sealedKey
            if (token.isEmpty()) continue
            val reused = previous?.extras?.get(sealedKey)?.takeIf { secrets.decrypt(it) == token }
            out = out + (sealedKey to (reused ?: secrets.encrypt(token)))
        }
        return out
    }

    /**
     * Secrets en clair pour la connexion uniquement. Un secret ILLISIBLE est retiré et signalé dans
     * [RevealedDevice.unreadable] (l'appelant refuse de se connecter et le purge) ; un échec PASSAGER
     * du Keystore va dans [RevealedDevice.unavailable] : le secret est peut-être intact, ne pas le purger.
     */
    fun reveal(device: Device, secrets: SecretStore): RevealedDevice {
        if (SEALED.values.none { it in device.extras }) return RevealedDevice(device)
        val extras = device.extras.toMutableMap()
        val unreadable = mutableMapOf<String, String>()
        val unavailable = mutableSetOf<String>()
        for ((plainKey, sealedKey) in SEALED) {
            val encrypted = extras.remove(sealedKey) ?: continue
            // Une valeur en clair déjà présente (saisie non enregistrée) reste prioritaire.
            if (plainKey in extras) continue
            when (val result = secrets.open(encrypted)) {
                is Decryption.Plain -> extras[plainKey] = result.value
                Decryption.Lost -> unreadable[sealedKey] = encrypted
                Decryption.Unavailable -> unavailable += sealedKey
            }
        }
        return RevealedDevice(device.copy(extras = extras), unreadable, unavailable)
    }

    /**
     * Seuls les secrets PERDUS ([Decryption.Lost]) sont listés, jamais ceux d'un Keystore momentanément
     * indisponible : le formulaire n'annonce pas un mot de passe « enregistré » qui ne l'est plus.
     */
    fun unreadable(device: Device, secrets: SecretStore): Map<String, String> =
        SEALED.values.mapNotNull { key -> device.extras[key]?.takeIf { secrets.open(it) == Decryption.Lost }?.let { key to it } }.toMap()

    /** Seulement s'ils n'ont pas changé entre-temps. */
    fun withoutUnreadable(device: Device, unreadable: Map<String, String>): Device {
        val stale = unreadable.filter { (key, value) -> device.extras[key] == value }.keys
        return if (stale.isEmpty()) device else device.copy(extras = device.extras - stale)
    }
}

/** [unavailable] : clés que le Keystore n'a pas pu lire POUR LE MOMENT (à conserver, réessayer plus tard). */
internal data class RevealedDevice(
    val device: Device,
    val unreadable: Map<String, String> = emptyMap(),
    val unavailable: Set<String> = emptySet(),
) {
    override fun toString(): String = "RevealedDevice(id=${device.id}, unreadable=${unreadable.keys}, unavailable=$unavailable)"
}

/** [secretLost] : un secret enregistré illisible vient d'être effacé. */
data class EditableDevice(val device: Device, val secretLost: Boolean)

/**
 * Sérialisation de la liste d'appareils, élément par élément : une entrée illisible (type
 * d'appareil inconnu après un retour à une version antérieure, JSON tronqué…) est ignorée à
 * la lecture mais conservée telle quelle, à sa place, à l'écriture, au lieu d'effacer toute la liste.
 */
internal object DeviceCodec {
    private val json = Json { ignoreUnknownKeys = true }

    /** Éléments du tableau ; `null` si [raw] existe mais n'est pas un tableau JSON lisible. */
    private fun elements(raw: String?): List<JsonElement>? =
        if (raw == null) emptyList() else runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()

    private fun JsonElement.toDevice(): Device? =
        runCatching { json.decodeFromJsonElement(Device.serializer(), this) }.getOrNull()

    /** Identifiant lu directement dans le JSON : permet de remplacer ou supprimer une entrée illisible. */
    private fun JsonElement.rawId(): String? =
        ((this as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun Device.toJson(): JsonElement = json.encodeToJsonElement(Device.serializer(), this)

    fun isReadable(raw: String?): Boolean = elements(raw) != null

    /** Appareils lisibles ; en cas de doublons d'identifiant, le premier lisible l'emporte. */
    fun decode(raw: String?): List<Device> = elements(raw).orEmpty().mapNotNull { it.toDevice() }.distinctBy { it.id }

    fun anyValid(raw: String?, predicate: (Device) -> Boolean): Boolean =
        elements(raw).orEmpty().any { e -> e.toDevice()?.let(predicate) == true }

    /**
     * Remplace toutes les entrées portant l'identifiant de [device] (lisibles ou non) par une
     * seule, à la place de la première ; sinon ajoute l'appareil en fin de liste.
     */
    fun upsert(raw: String?, device: Device): String {
        var placed = false
        val out = elements(raw).orEmpty().mapNotNull { e ->
            when {
                e.rawId() != device.id -> e
                placed -> null
                else -> device.toJson().also { placed = true }
            }
        }
        return JsonArray(if (placed) out else out + device.toJson()).toString()
    }

    fun remove(raw: String?, id: String): String =
        JsonArray(elements(raw).orEmpty().filterNot { it.rawId() == id }).toString()

    /**
     * Transformation de toute la liste lisible ; les entrées illisibles sont conservées, en tête.
     * Le dépôt utilise [upsert] / [remove], qui préservent aussi les positions.
     */
    fun update(raw: String?, transform: (List<Device>) -> List<Device>): String {
        val (valid, unreadable) = elements(raw).orEmpty().partition { it.toDevice() != null }
        val devices = transform(valid.mapNotNull { it.toDevice() })
        return JsonArray(unreadable + devices.map { it.toJson() }).toString()
    }

    /** Les entrées illisibles restent intactes. */
    fun mapValid(raw: String?, transform: (Device) -> Device): String =
        JsonArray(elements(raw).orEmpty().map { e -> e.toDevice()?.let { transform(it).toJson() } ?: e }).toString()
}
