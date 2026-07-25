package com.wangzexiang.quncang.jobs.security

/**
 * Boundary for device-bound authenticated encryption of short sensitive database values.
 * Implementations must use randomized authenticated encryption and must not log plaintext.
 */
interface SensitiveValueCodec {
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue

    @Throws(SensitiveValueUnavailableException::class)
    fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray
}

class EncryptedValue private constructor(private val value: ByteArray) {
    fun copyBytes(): ByteArray = value.copyOf()
    fun isNotEmpty(): Boolean = value.isNotEmpty()

    override fun equals(other: Any?): Boolean =
        other is EncryptedValue && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "EncryptedValue(bytes=${value.size})"

    companion object {
        fun fromCiphertext(value: ByteArray): EncryptedValue {
            require(value.isNotEmpty()) { "Encrypted value must not be empty" }
            return EncryptedValue(value.copyOf())
        }
    }
}

object SensitiveFieldAad {
    fun forRecord(jobId: String, fieldCode: String, recordKey: String): ByteArray {
        require(jobId.isNotBlank() && fieldCode.isNotBlank() && recordKey.isNotBlank())
        return listOf(jobId, fieldCode, recordKey)
            .joinToString(separator = "") { value -> "${value.toByteArray().size}:$value" }
            .toByteArray(Charsets.UTF_8)
    }
}

class SensitiveValueUnavailableException(cause: Throwable? = null) :
    Exception("Sensitive local task data is unavailable", cause)
