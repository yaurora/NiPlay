package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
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
 * File-backed storage under [Context.getNoBackupFilesDir] for large AirPlay pairing keys and
 * Lockdown certificates/private keys, avoiding XML bloat and SharedPreferences QueuedWork ANRs.
 */
internal object AirPlayCredentialStore {
    private const val TAG = "DiPlay-AirPlayCreds"
    private const val DIR_NAME = "airplay-credentials"
    private const val PAIRINGS_FILE = "pairings.bin"
    private const val LOCKDOWN_FILE = "lockdown.bin"
    private const val PAIRINGS_MAGIC = 0x44505052 // "DPPR"
    private const val LOCKDOWN_MAGIC = 0x44504C44 // "DPLD"
    private const val FORMAT_VERSION = 1
    private const val MAX_PAIRINGS = 1024
    private const val MAX_BLOB_BYTES = 1_048_576

    private const val LEGACY_PREFS = "xcertplay_airplay"
    private const val KEY_PAIRING_IDS = "pairing_ids"
    private const val KEY_LOCKDOWN_HOST_ID = "lockdown_host_id"
    private const val KEY_LOCKDOWN_SYSTEM_BUID = "lockdown_system_buid"
    private const val KEY_LOCKDOWN_WIFI_MAC = "lockdown_wifi_mac"
    private const val KEY_LOCKDOWN_DEVICE_PUBLIC = "lockdown_device_public"
    private const val KEY_LOCKDOWN_DEVICE_CERT = "lockdown_device_cert"
    private const val KEY_LOCKDOWN_HOST_PRIVATE = "lockdown_host_private"
    private const val KEY_LOCKDOWN_HOST_CERT = "lockdown_host_cert"
    private const val KEY_LOCKDOWN_ROOT_PRIVATE = "lockdown_root_private"
    private const val KEY_LOCKDOWN_ROOT_CERT = "lockdown_root_cert"

    private val LEGACY_LOCKDOWN_KEYS = listOf(
        KEY_LOCKDOWN_HOST_ID,
        KEY_LOCKDOWN_SYSTEM_BUID,
        KEY_LOCKDOWN_WIFI_MAC,
        KEY_LOCKDOWN_DEVICE_PUBLIC,
        KEY_LOCKDOWN_DEVICE_CERT,
        KEY_LOCKDOWN_HOST_PRIVATE,
        KEY_LOCKDOWN_HOST_CERT,
        KEY_LOCKDOWN_ROOT_PRIVATE,
        KEY_LOCKDOWN_ROOT_CERT,
    )

    private val lock = Any()

    fun loadPairings(context: Context, onSave: (String, ByteArray) -> Unit): PairingStore {
        val app = context.applicationContext
        val store = PairingStore(onSave)
        synchronized(lock) {
            migrateLegacyPairingsIfNeededLocked(app)
            val entries = readPairingsLocked(pairingsFile(app))
            for ((identifier, key) in entries) {
                store.load(identifier, key)
            }
        }
        return store
    }

    fun savePairing(context: Context, identifier: String, longTermPublicKey: ByteArray) {
        val app = context.applicationContext
        synchronized(lock) {
            migrateLegacyPairingsIfNeededLocked(app)
            val file = pairingsFile(app)
            val entries = readPairingsLocked(file).toMap(linkedMapOf())
            entries[identifier] = longTermPublicKey.copyOf()
            writePairingsLocked(file, entries)
        }
    }

    fun loadLockdownRecord(context: Context): LockdownPairRecord? {
        val app = context.applicationContext
        synchronized(lock) {
            migrateLegacyLockdownIfNeededLocked(app)
            return readLockdownLocked(lockdownFile(app))
        }
    }

    fun saveLockdownRecord(context: Context, record: LockdownPairRecord) {
        val app = context.applicationContext
        synchronized(lock) {
            writeLockdownLocked(lockdownFile(app), record)
            removeLegacyLockdownKeys(app)
        }
    }

    fun clearLockdownRecord(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            val file = lockdownFile(app)
            if (file.exists()) file.delete()
            removeLegacyLockdownKeys(app)
        }
    }

    private fun storeDir(app: Context): File = File(app.noBackupFilesDir, DIR_NAME)

    private fun pairingsFile(app: Context): File = File(storeDir(app), PAIRINGS_FILE)

    private fun lockdownFile(app: Context): File = File(storeDir(app), LOCKDOWN_FILE)

    private fun migrateLegacyPairingsIfNeededLocked(app: Context) {
        val file = pairingsFile(app)
        if (file.exists()) return
        val prefs = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_PAIRING_IDS, emptySet()).orEmpty()
        if (ids.isEmpty()) return
        val migrated = linkedMapOf<String, ByteArray>()
        for (id in ids) {
            val hex = prefs.getString("pairing.$id", null) ?: continue
            runCatching { decodeHex(hex) }.getOrNull()?.let { migrated[id] = it }
        }
        if (migrated.isNotEmpty()) {
            writePairingsLocked(file, migrated)
        }
        val edit = prefs.edit().remove(KEY_PAIRING_IDS)
        for (id in ids) edit.remove("pairing.$id")
        edit.apply()
    }

    private fun migrateLegacyLockdownIfNeededLocked(app: Context) {
        val file = lockdownFile(app)
        if (file.exists()) return
        val prefs = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val hostId = prefs.getString(KEY_LOCKDOWN_HOST_ID, null) ?: return
        val systemBuid = prefs.getString(KEY_LOCKDOWN_SYSTEM_BUID, null) ?: return
        val wifiMac = prefs.getString(KEY_LOCKDOWN_WIFI_MAC, null) ?: return
        val devicePublic = prefs.getString(KEY_LOCKDOWN_DEVICE_PUBLIC, null) ?: return
        val deviceCert = prefs.getString(KEY_LOCKDOWN_DEVICE_CERT, null) ?: return
        val hostPrivate = prefs.getString(KEY_LOCKDOWN_HOST_PRIVATE, null) ?: return
        val hostCert = prefs.getString(KEY_LOCKDOWN_HOST_CERT, null) ?: return
        val rootPrivate = prefs.getString(KEY_LOCKDOWN_ROOT_PRIVATE, null) ?: return
        val rootCert = prefs.getString(KEY_LOCKDOWN_ROOT_CERT, null) ?: return
        val record = runCatching {
            LockdownPairRecord.restore(
                hostId = hostId,
                systemBuid = systemBuid,
                wifiMacAddress = wifiMac,
                devicePublicKeyPem = decodeHex(devicePublic),
                deviceCertificatePem = decodeHex(deviceCert),
                hostPrivateKeyPem = decodeHex(hostPrivate),
                hostCertificatePem = decodeHex(hostCert),
                rootPrivateKeyPem = decodeHex(rootPrivate),
                rootCertificatePem = decodeHex(rootCert),
            )
        }.onFailure {
            Log.w(TAG, "Ignoring corrupt legacy lockdown record during migration", it)
        }.getOrNull() ?: return
        writeLockdownLocked(file, record)
        removeLegacyLockdownKeys(app)
    }

    private fun removeLegacyLockdownKeys(app: Context) {
        val prefs = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        if (LEGACY_LOCKDOWN_KEYS.none(prefs::contains)) return
        val edit = prefs.edit()
        for (key in LEGACY_LOCKDOWN_KEYS) edit.remove(key)
        edit.apply()
    }

    private fun readPairingsLocked(file: File): Map<String, ByteArray> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                require(magic == PAIRINGS_MAGIC && version == FORMAT_VERSION) {
                    "Unexpected pairings store header magic=$magic version=$version"
                }
                val count = input.readInt()
                require(count in 0..MAX_PAIRINGS) { "Invalid pairing count $count" }
                val result = linkedMapOf<String, ByteArray>()
                repeat(count) {
                    val identifier = input.readUTF()
                    val key = readBoundedBytes(input)
                    result[identifier] = key
                }
                result
            }
        }.onFailure {
            Log.w(TAG, "Ignoring unreadable pairings store", it)
        }.getOrDefault(emptyMap())
    }

    private fun writePairingsLocked(file: File, entries: Map<String, ByteArray>) {
        writeAtomicallyLocked(file) { output ->
            output.writeInt(PAIRINGS_MAGIC)
            output.writeInt(FORMAT_VERSION)
            output.writeInt(entries.size)
            for ((identifier, key) in entries) {
                output.writeUTF(identifier)
                writeBytes(output, key)
            }
        }
    }

    private fun readLockdownLocked(file: File): LockdownPairRecord? {
        if (!file.exists()) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                require(magic == LOCKDOWN_MAGIC && version == FORMAT_VERSION) {
                    "Unexpected lockdown store header magic=$magic version=$version"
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
        }.onFailure {
            Log.w(TAG, "Ignoring unreadable lockdown credential file", it)
        }.getOrNull()
    }

    private fun writeLockdownLocked(file: File, record: LockdownPairRecord) {
        writeAtomicallyLocked(file) { output ->
            output.writeInt(LOCKDOWN_MAGIC)
            output.writeInt(FORMAT_VERSION)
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

    private fun decodeHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex string must have even length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
