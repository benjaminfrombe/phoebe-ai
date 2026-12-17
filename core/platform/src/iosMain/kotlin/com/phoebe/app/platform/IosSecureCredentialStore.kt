@file:OptIn(kotlinx.cinterop.BetaInteropApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.phoebe.app.platform

import com.phoebe.app.domain.ListenBrainzCredentialStorageStatus
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

actual fun createSecureCredentialStore(): SecureCredentialStore = IosSecureCredentialStore()

internal open class IosSecureCredentialStore(
    private val service: String = IosListenBrainzService,
) : SecureCredentialStore {
    override val availability: SecureCredentialAvailability = SecureCredentialAvailability(
        status = ListenBrainzCredentialStorageStatus.PersistentSecure,
        description = "iOS Keychain",
    )

    override suspend fun read(key: SecureCredentialKey): String? = memScoped {
        val result = alloc<CFTypeRefVar>()
        val status = withKeychainDictionary {
            addConstant(kSecClass, kSecClassGenericPassword)
            addService()
            addAccount(key)
            addConstant(kSecReturnData, kCFBooleanTrue)
            addConstant(kSecMatchLimit, kSecMatchLimitOne)
            SecItemCopyMatching(ref, result.ptr)
        }
        if (status == errSecItemNotFound) return@memScoped null
        if (status != errSecSuccess) return@memScoped null
        val dataRef = result.value ?: return@memScoped null
        val value = (dataRef as CFDataRef).toByteArray().decodeToString()
        CFRelease(dataRef)
        value
    }

    override suspend fun write(key: SecureCredentialKey, value: String) {
        delete(key)
        val status = withKeychainDictionary {
            addConstant(kSecClass, kSecClassGenericPassword)
            addService()
            addAccount(key)
            addConstant(kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            addData(kSecValueData, value.encodeToByteArray())
            SecItemAdd(ref, null)
        }
        if (status != errSecSuccess) {
            error("Unable to store ${key.account} in the iOS Keychain (OSStatus $status).")
        }
    }

    override suspend fun delete(key: SecureCredentialKey) {
        withKeychainDictionary {
            addConstant(kSecClass, kSecClassGenericPassword)
            addService()
            addAccount(key)
            SecItemDelete(ref)
        }
    }

    private fun KeychainDictionary.addService() {
        addString(kSecAttrService, service)
    }

    private fun KeychainDictionary.addAccount(key: SecureCredentialKey) {
        addString(kSecAttrAccount, key.account)
    }
}

private val SecureCredentialKey.account: String
    get() = when (this) {
        SecureCredentialKey.ListenBrainzUserToken -> "userToken"
        SecureCredentialKey.LastFmSharedSecret -> "lastFmSharedSecret"
        SecureCredentialKey.LastFmSessionKey -> "lastFmSessionKey"
        SecureCredentialKey.RemoteControlPairedDevices -> "remoteControlPairedDevices"
        SecureCredentialKey.RemoteControlClientSecrets -> "remoteControlClientSecrets"
        SecureCredentialKey.AiPlaylistApiKey -> "aiPlaylistApiKey"
    }

/**
 * Builds a SecItem query dictionary with CoreFoundation directly.
 *
 * Bridging a Kotlin Map (or an NSMutableDictionary) with CFBridgingRetain boxes the
 * raw CFStringRef/CFTypeRef pointers, and the Security framework rejects the result
 * with errSecParam (-50). The kSec* constants are already CFTypeRefs and are passed
 * straight through; strings and data we create ourselves are bridged with
 * CFBridgingRetain and released right after CFDictionaryAddValue retains them.
 */
private inline fun <T> withKeychainDictionary(
    block: KeychainDictionary.() -> T,
): T = memScoped {
    val ref = CFDictionaryCreateMutable(
        null,
        8,
        kCFTypeDictionaryKeyCallBacks.ptr,
        kCFTypeDictionaryValueCallBacks.ptr,
    ) ?: error("Unable to create CFMutableDictionary for the iOS Keychain query.")
    val dictionary = KeychainDictionary(ref)
    try {
        block(dictionary)
    } finally {
        dictionary.close()
    }
}

private class KeychainDictionary constructor(
    val ref: CFMutableDictionaryRef,
) : AutoCloseable {
    fun addConstant(key: CFStringRef?, value: COpaquePointer?) {
        CFDictionaryAddValue(ref, key, value)
    }

    fun addString(key: CFStringRef?, value: String) {
        val cfString = CFStringCreateWithCString(null, value, kCFStringEncodingUTF8)
        try {
            CFDictionaryAddValue(ref, key, cfString)
        } finally {
            CFRelease(cfString)
        }
    }

    fun addData(key: CFStringRef?, value: ByteArray) {
        val cfData = CFBridgingRetain(value.toNSData()) as CFDataRef
        try {
            CFDictionaryAddValue(ref, key, cfData)
        } finally {
            CFRelease(cfData)
        }
    }

    override fun close() {
        CFRelease(ref)
    }
}

private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData.create(bytes = null, length = 0u)
    return usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
    }
}

private fun CFDataRef.toByteArray(): ByteArray {
    val length = CFDataGetLength(this).toInt()
    if (length <= 0) return ByteArray(0)
    val bytes = CFDataGetBytePtr(this) ?: return ByteArray(0)
    return ByteArray(length) { index ->
        bytes[index].toByte()
    }
}

private const val IosListenBrainzService = "com.phoebe.listenbrainz"
