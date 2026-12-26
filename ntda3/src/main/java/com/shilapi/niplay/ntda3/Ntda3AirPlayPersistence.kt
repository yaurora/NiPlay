package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * App-private AirPlay accessory identity and paired controllers, with the upstream host's
 * semantics and preference keys. The upstream helper lives in `:common`, which this API 19
 * host cannot depend on. Separate from the local MFi identity assets: those authenticate the
 * accessory, this is what the iPhone recognises and remembers.
 */
internal object Ntda3AirPlayPersistence {
    /** Preference file name; tests isolate it. */
    internal const val PREFERENCES = "xcertplay_airplay"
    private const val KEY_IDENT_PRIVATE = "identity_private"
    private const val KEY_IDENT_PUBLIC = "identity_public"
    private const val KEY_PAIRING_ID = "pairing_id"
    private const val KEY_PAIRING_IDS = "pairing_ids"
    private const val PAIRING_KEY_PREFIX = "pairing."
    private const val LOCKDOWN_FILE = "niplay_lockdown_pair.bin"
    private const val LOCKDOWN_MAGIC = 0x4E4C4431 // "NLD1"
    private const val LOCKDOWN_FORMAT_VERSION = 1
    private const val MAX_BLOB_BYTES = 1_048_576
    private val lockdownLock = Any()

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /**
     * The unit's accessory keys, generated once and reused by every later controller. A partially
     * written record is an error, not an absent identity: regenerating it would silently unpair the
     * iPhone, so it reaches the caller's unreadable-state path instead.
     */
    fun loadIdentity(context: Context): AirPlayIdentity {
        val prefs = prefs(context)
        val privateKey = prefs.getString(KEY_IDENT_PRIVATE, null)
        val publicKey = prefs.getString(KEY_IDENT_PUBLIC, null)
        val pairingId = prefs.getString(KEY_PAIRING_ID, null)
        if (privateKey == null && publicKey == null && pairingId == null) {
            return AirPlayIdentity.generate().also { identity ->
                prefs.edit()
                    .putString(KEY_IDENT_PRIVATE, identity.privateKey.toHex())
                    .putString(KEY_IDENT_PUBLIC, identity.publicKey.toHex())
                    .putString(KEY_PAIRING_ID, identity.pairingId)
                    .apply()
            }
        }
        check(privateKey != null && publicKey != null && pairingId != null) {
            "stored AirPlay identity is incomplete"
        }
        return AirPlayIdentity(privateKey.decodeHex(), publicKey.decodeHex(), pairingId)
    }

    /** Already paired controllers; every new pairing is written back through the store's save. */
    fun loadPairings(context: Context): PairingStore {
        val appContext = context.applicationContext ?: context
        val prefs = prefs(appContext)
        val store = PairingStore { identifier, longTermPublicKey ->
            savePairing(appContext, identifier, longTermPublicKey)
        }
        for (identifier in prefs.getStringSet(KEY_PAIRING_IDS, emptySet()).orEmpty()) {
            val stored = prefs.getString(PAIRING_KEY_PREFIX + identifier, null)
            // An identifier without its key means unreadable state, not "never paired":
            // dropping it silently would forget an iPhone that is still paired.
            check(!stored.isNullOrEmpty()) { "stored pairing is missing its key" }
            store.load(identifier, stored.decodeHex())
        }
        return store
    }

    private fun savePairing(context: Context, identifier: String, longTermPublicKey: ByteArray) {
        val prefs = prefs(context)
        val identifiers = prefs.getStringSet(KEY_PAIRING_IDS, emptySet()).orEmpty().toMutableSet()
        identifiers.add(identifier)
        prefs.edit()
            .putString(PAIRING_KEY_PREFIX + identifier, longTermPublicKey.toHex())
            .putStringSet(KEY_PAIRING_IDS, identifiers)
            .apply()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.decodeHex(): ByteArray {
        require(length % 2 == 0) { "hex string must have even length" }
        return ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    fun hasLockdownRecord(context: Context): Boolean = synchronized(lockdownLock) {
        lockdownFile(context).isFile
    }

    fun loadLockdownRecord(context: Context): LockdownPairRecord? {
        val file = lockdownFile(context)
        synchronized(lockdownLock) {
            if (!file.isFile) return null
            return runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                    val magic = input.readInt()
                    val version = input.readInt()
                    require(magic == LOCKDOWN_MAGIC && version == LOCKDOWN_FORMAT_VERSION) {
                        "Unexpected lockdown header magic=$magic version=$version"
                    }
                    LockdownPairRecord.restore(
                        hostId = input.readUTF(),
                        systemBuid = input.readUTF(),
                        wifiMacAddress = input.readUTF(),
                        devicePublicKeyPem = readBoundedBytes(input),
                        deviceCertificatePem = readBoundedBytes(input),
                        hostPrivateKeyPem = readBoundedBytes(input),
                        hostCertificatePem = readBoundedBytes(input),
                        rootPrivateKeyPem = readBoundedBytes(input),
                        rootCertificatePem = readBoundedBytes(input),
                    )
                }
            }.onFailure { error ->
                Log.w("NiPlay", "Ignoring unreadable lockdown pair record", error)
            }.getOrNull()
        }
    }

    fun saveLockdownRecord(context: Context, record: LockdownPairRecord) {
        val file = lockdownFile(context)
        synchronized(lockdownLock) {
            writeAtomicallyLocked(file) { output ->
                output.writeInt(LOCKDOWN_MAGIC)
                output.writeInt(LOCKDOWN_FORMAT_VERSION)
                output.writeUTF(record.hostId)
                output.writeUTF(record.systemBuid)
                output.writeUTF(record.wifiMacAddress)
                writeBytes(output, record.devicePublicKeyPem)
                writeBytes(output, record.deviceCertificatePem)
                writeBytes(output, record.hostPrivateKeyPem)
                writeBytes(output, record.hostCertificatePem)
                writeBytes(output, record.rootPrivateKeyPem)
                writeBytes(output, record.rootCertificatePem)
            }
        }
    }

    fun clearLockdownRecord(context: Context) {
        val file = lockdownFile(context)
        synchronized(lockdownLock) {
            if (file.exists()) file.delete()
        }
    }

    private fun lockdownFile(context: Context): File =
        File((context.applicationContext ?: context).filesDir, LOCKDOWN_FILE)

    private fun writeAtomicallyLocked(target: File, writer: (DataOutputStream) -> Unit) {
        val dir = target.parentFile
        if (dir != null && !dir.exists()) check(dir.mkdirs()) { "Cannot create ${dir.absolutePath}" }
        val temp = File(dir, "${target.name}.tmp")
        try {
            FileOutputStream(temp).use { fos ->
                val data = DataOutputStream(BufferedOutputStream(fos))
                writer(data)
                data.flush()
                runCatching { fos.fd.sync() }
            }
            temp.setReadable(false, false)
            temp.setReadable(true, true)
            if (!temp.renameTo(target)) {
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) { "Cannot replace ${target.name}" }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun readBoundedBytes(input: DataInputStream): ByteArray {
        val length = input.readInt()
        require(length in 0..MAX_BLOB_BYTES) { "Credential field out of bounds: $length" }
        return ByteArray(length).also(input::readFully)
    }

    private fun writeBytes(output: DataOutputStream, bytes: ByteArray) {
        require(bytes.size <= MAX_BLOB_BYTES) { "Credential field exceeds max size: ${bytes.size}" }
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}
