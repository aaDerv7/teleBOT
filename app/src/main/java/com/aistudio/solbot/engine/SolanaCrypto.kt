package com.aistudio.solbot.engine

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64

object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val INDEXES = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    fun encode(input: ByteArray): String {
        if (input.isEmpty()) return ""
        val copy = input.copyOf()
        var zeros = 0
        while (zeros < copy.size && copy[zeros].toInt() == 0) zeros++
        val encoded = CharArray(copy.size * 2)
        var outputStart = encoded.size
        var inputStart = zeros
        while (inputStart < copy.size) {
            encoded[--outputStart] = ALPHABET[divmod(copy, inputStart, 256, 58)]
            if (copy[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < encoded.size && encoded[outputStart] == ALPHABET[0]) outputStart++
        repeat(zeros) { encoded[--outputStart] = ALPHABET[0] }
        return String(encoded, outputStart, encoded.size - outputStart)
    }

    fun decode(input: String): ByteArray? {
        if (input.isEmpty()) return ByteArray(0)
        val input58 = ByteArray(input.length)
        for (i in input.indices) {
            val c = input[i].code
            val digit = if (c < 128) INDEXES[c] else -1
            if (digit < 0) return null
            input58[i] = digit.toByte()
        }
        var zeros = 0
        while (zeros < input58.size && input58[zeros].toInt() == 0) zeros++
        val decoded = ByteArray(input.length)
        var outputStart = decoded.size
        var inputStart = zeros
        while (inputStart < input58.size) {
            decoded[--outputStart] = divmod(input58, inputStart, 58, 256).toByte()
            if (input58[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < decoded.size && decoded[outputStart].toInt() == 0) outputStart++
        return decoded.copyOfRange(outputStart - zeros, decoded.size)
    }

    private fun divmod(number: ByteArray, firstDigit: Int, base: Int, divisor: Int): Int {
        var remainder = 0
        for (i in firstDigit until number.size) {
            val digit = number[i].toInt() and 0xFF
            val temp = remainder * base + digit
            number[i] = (temp / divisor).toByte()
            remainder = temp % divisor
        }
        return remainder
    }
}

object SolanaCrypto {
    private val ED25519_P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val ED25519_D = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(ED25519_P))
        .mod(ED25519_P)
    private val ED25519_LEGENDRE_EXP = ED25519_P.subtract(BigInteger.ONE).shiftRight(1)
    private val PDA_MARKER = "ProgramDerivedAddress".toByteArray(Charsets.UTF_8)
    private val SOLANA_ADDRESS_REGEX = Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$")

    fun isValidAddress(value: String): Boolean = SOLANA_ADDRESS_REGEX.matches(value.trim())

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun isEd25519Point(compressed: ByteArray): Boolean {
        if (compressed.size != 32) return false
        val encodedY = compressed.copyOf()
        encodedY[31] = (encodedY[31].toInt() and 0x7F).toByte()
        var y = BigInteger.ZERO
        for (i in 31 downTo 0) {
            y = y.shiftLeft(8).or(BigInteger.valueOf((encodedY[i].toInt() and 0xFF).toLong()))
        }
        if (y >= ED25519_P) return false
        val y2 = y.multiply(y).mod(ED25519_P)
        val numerator = y2.subtract(BigInteger.ONE).mod(ED25519_P)
        val denominator = ED25519_D.multiply(y2).add(BigInteger.ONE).mod(ED25519_P)
        if (denominator == BigInteger.ZERO) return false
        val x2 = numerator.multiply(denominator.modInverse(ED25519_P)).mod(ED25519_P)
        return x2 == BigInteger.ZERO || x2.modPow(ED25519_LEGENDRE_EXP, ED25519_P) == BigInteger.ONE
    }

    fun derivePda(seeds: List<ByteArray>, programId: String): String? {
        val program = Base58.decode(programId) ?: return null
        if (program.size != 32) return null
        val seedLen = seeds.sumOf { it.size }
        val input = ByteArray(seedLen + 1 + program.size + PDA_MARKER.size)
        var pos = 0
        for (s in seeds) {
            System.arraycopy(s, 0, input, pos, s.size)
            pos += s.size
        }
        val bumpIdx = pos
        pos += 1
        System.arraycopy(program, 0, input, pos, program.size)
        pos += program.size
        System.arraycopy(PDA_MARKER, 0, input, pos, PDA_MARKER.size)

        for (bump in 255 downTo 0) {
            input[bumpIdx] = bump.toByte()
            val digest = sha256(input)
            if (!isEd25519Point(digest)) {
                return Base58.encode(digest)
            }
        }
        return null
    }

    data class SolanaKeypair(val seed32: ByteArray, val publicKey32: ByteArray) {
        val publicAddress: String get() = Base58.encode(publicKey32)
    }

    fun keypairFromBase58(value: String): SolanaKeypair {
        val decoded = Base58.decode(value.trim())
            ?: throw IllegalArgumentException("Invalid Base58 private key")
        val seed = when (decoded.size) {
            32 -> decoded
            64 -> decoded.copyOfRange(0, 32)
            else -> throw IllegalArgumentException("Private key must be a Base58 Solana key (32 or 64 bytes)")
        }
        val params = Ed25519PrivateKeyParameters(seed, 0)
        val pub = params.generatePublicKey().encoded
        if (decoded.size == 64) {
            val expectedPub = decoded.copyOfRange(32, 64)
            if (!pub.contentEquals(expectedPub)) {
                throw IllegalArgumentException("Invalid 64-byte Solana secret key")
            }
        }
        return SolanaKeypair(seed, pub)
    }

    fun buildSignedTransferTxBase64(
        keypair: SolanaKeypair,
        destinationAddress: String,
        lamports: Long,
        recentBlockhashBase58: String
    ): String {
        val destBytes = Base58.decode(destinationAddress.trim())
            ?: throw IllegalArgumentException("Invalid destination address")
        if (destBytes.size != 32) throw IllegalArgumentException("Destination must be 32 bytes")
        val blockhashBytes = Base58.decode(recentBlockhashBase58.trim())
            ?: throw IllegalArgumentException("Invalid recent blockhash")
        if (blockhashBytes.size != 32) throw IllegalArgumentException("Blockhash must be 32 bytes")

        val systemProgramBytes = ByteArray(32) // 11111111111111111111111111111111

        // Transfer instruction data: [2,0,0,0] (u32 LE) + lamports (u64 LE)
        val ixData = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putLong(lamports)
            .array()

        // Legacy Message: header + accountKeys + recentBlockhash + instructions
        val msg = ByteArrayOutputStream()
        msg.write(1) // numRequiredSignatures
        msg.write(0) // numReadonlySignedAccounts
        msg.write(1) // numReadonlyUnsignedAccounts (SystemProgram)
        msg.write(3) // compact-u16 account count = 3
        msg.write(keypair.publicKey32) // index 0: fee payer & sender (signer, writable)
        msg.write(destBytes) // index 1: receiver (writable)
        msg.write(systemProgramBytes) // index 2: SystemProgram (readonly)
        msg.write(blockhashBytes) // recentBlockhash (32 bytes)
        msg.write(1) // compact-u16 instruction count = 1
        msg.write(2) // programIdIndex = 2
        msg.write(2) // compact-u16 account indices count = 2
        msg.write(0) // from index
        msg.write(1) // to index
        msg.write(ixData.size) // compact-u16 data length = 12
        msg.write(ixData)

        val messageBytes = msg.toByteArray()
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(keypair.seed32, 0))
        signer.update(messageBytes, 0, messageBytes.size)
        val signature64 = signer.generateSignature()

        val tx = ByteArrayOutputStream()
        tx.write(1) // compact-u16 signature count = 1
        tx.write(signature64)
        tx.write(messageBytes)
        return Base64.getEncoder().encodeToString(tx.toByteArray())
    }

    fun buildUnsignedTransferMessageBase64(
        payerPub32: ByteArray,
        recentBlockhashBase58: String
    ): String {
        val blockhashBytes = Base58.decode(recentBlockhashBase58.trim())
            ?: throw IllegalArgumentException("Invalid recent blockhash")
        val systemProgramBytes = ByteArray(32)
        val ixData = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putLong(1L)
            .array()
        val msg = ByteArrayOutputStream()
        msg.write(1)
        msg.write(0)
        msg.write(1)
        msg.write(2)
        msg.write(payerPub32)
        msg.write(systemProgramBytes)
        msg.write(blockhashBytes)
        msg.write(1)
        msg.write(1)
        msg.write(2)
        msg.write(0)
        msg.write(0)
        msg.write(ixData.size)
        msg.write(ixData)
        return Base64.getEncoder().encodeToString(msg.toByteArray())
    }
}
