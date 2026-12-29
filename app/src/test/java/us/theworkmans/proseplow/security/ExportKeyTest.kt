package us.theworkmans.proseplow.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Verifies the 8,192-word dictionary invariants of [ExportKeyWords] and the 128-bit secret +
 * 2-bit SHA-256 checksum encoding, normalisation and rejection behaviour of [ExportKey].
 */
class ExportKeyTest {

    @Test
    fun dictionaryHas8192UniqueSortedPlainAsciiWordsAndMatchesFrozenDigest() {
        val words = ExportKeyWords.WORDS
        assertEquals(8192, words.size)
        assertEquals(8192, words.toSet().size)
        assertEquals(words.sorted(), words)
        val asciiWord = Regex("^[a-z]{4,7}$")
        for (word in words) {
            assertTrue("word '$word' violates lowercase ASCII pattern", asciiWord.matches(word))
        }
        for ((index, word) in words.withIndex()) {
            assertEquals(index, ExportKeyWords.INDEX_BY_WORD[word])
        }
        val tableSha = sha256Hex(words.joinToString(" "))
        assertEquals(
            "a1e6e9499ae4284c6ea1d605bc90c5d1b3686bb39088168d9ce992272bcc1630",
            tableSha,
        )
    }

    @Test
    fun dictionaryExcludesBlockedSlursProfanityAndUsUkSpellingDuplicates() {
        val words = ExportKeyWords.WORDS
        val wordSet = words.toSet()

        // Blocklist verified by salted 64-bit SHA-256 prefix so offensive terms never appear as
        // plaintext literals in the repository while any regression still fails immediately.
        for (word in words) {
            val prefix = sha256Hex("proseplow-export-blocklist:v1:$word").substring(0, 16)
            assertFalse("blocked term present in ExportKeyWords: '$word'", prefix in BLOCKED_TERM_PREFIXES)
        }

        val suffixPairs = listOf(
            "our" to "or",
            "ours" to "ors",
            "oured" to "ored",
            "ouring" to "oring",
            "ise" to "ize",
            "ised" to "ized",
            "ises" to "izes",
            "ising" to "izing",
            "yse" to "yze",
            "ysed" to "yzed",
            "ogue" to "og",
            "ogues" to "ogs",
            "ence" to "ense",
            "ences" to "enses",
            "elled" to "eled",
            "elling" to "eling",
            "eller" to "eler",
        )
        for (word in words) {
            for ((uk, us) in suffixPairs) {
                if (word.endsWith(uk) && word.length > uk.length + 1) {
                    val alt = word.dropLast(uk.length) + us
                    assertFalse("US/UK pair '$alt' and '$word' both present", alt in wordSet)
                }
            }
            if (word.endsWith("re") && word.length >= 5 && word[word.length - 3] !in "aeiou") {
                val alt = word.dropLast(2) + "er"
                assertFalse("US/UK -er/-re pair '$alt' and '$word' both present", alt in wordSet)
            }
            if (word.endsWith("ll") && word.length >= 5) {
                val alt = word.dropLast(1)
                assertFalse("single/double-l pair '$alt' and '$word' both present", alt in wordSet)
            }
        }
        val explicitDialectPairs = listOf(
            "gray" to "grey",
            "plow" to "plough",
            "cozy" to "cosy",
            "skeptic" to "sceptic",
            "sulfur" to "sulphur",
            "mold" to "mould",
            "molt" to "moult",
            "check" to "cheque",
            "draft" to "draught",
            "curb" to "kerb",
            "tire" to "tyre",
            "program" to "programme",
            "story" to "storey",
            "wagon" to "waggon",
            "woolen" to "woollen",
            "phony" to "phoney",
            "practice" to "practise",
        )
        for ((us, uk) in explicitDialectPairs) {
            assertFalse("US/UK pair '$us' and '$uk' both present", us in wordSet && uk in wordSet)
        }
    }

    @Test
    fun roundTripsRandomKeysAndNormalisesCaseWhitespaceAndHyphens() {
        val random = SecureRandom(ByteArray(32) { (it + 7).toByte() })
        repeat(50) {
            val generated = ExportKey.generate(random)
            val expectedRaw = generated.rawBytes.copyOf()
            assertEquals(16, expectedRaw.size)
            assertEquals(10, generated.words.size)

            val parsedExact = ExportKey.parse(generated.phrase.toCharArray())
            assertTrue(parsedExact is ExportKey.ParseResult.Valid)
            assertArrayEquals(expectedRaw, (parsedExact as ExportKey.ParseResult.Valid).rawBytes)

            val noisy = "  " + generated.words.mapIndexed { idx, w ->
                if (idx % 2 == 0) w.uppercase() else w
            }.joinToString(if (it % 2 == 0) " - " else "\n\t") + "  "
            val parsedNoisy = ExportKey.parse(noisy.toCharArray())
            assertTrue(parsedNoisy is ExportKey.ParseResult.Valid)
            assertArrayEquals(expectedRaw, (parsedNoisy as ExportKey.ParseResult.Valid).rawBytes)

            generated.wipeRaw()
            assertTrue(generated.rawBytes.all { byte -> byte == 0.toByte() })
        }
    }

    @Test
    fun boundaryAllZeroAndAllOneKeysRoundTrip() {
        for (fill in listOf(0x00.toByte(), 0xff.toByte(), 0xa5.toByte())) {
            val raw = ByteArray(16) { fill }
            val phrase = ExportKey.encodeWords(raw).joinToString(" ")
            val parsed = ExportKey.parse(phrase.toCharArray()) as ExportKey.ParseResult.Valid
            assertArrayEquals(raw, parsed.rawBytes)
        }
    }

    @Test
    fun rejectsEmptyWrongCountUnknownWordsAndChecksumMismatches() {
        assertEquals(ExportKey.ParseResult.Empty, ExportKey.parse("   \t\n  ".toCharArray()))

        val valid = ExportKey.encodeWords(ByteArray(16) { (it * 13 + 5).toByte() })
        val nineWords = valid.take(9).joinToString(" ")
        assertEquals(ExportKey.ParseResult.WrongWordCount(9), ExportKey.parse(nineWords.toCharArray()))

        val elevenWords = (valid + valid.first()).joinToString(" ")
        assertEquals(ExportKey.ParseResult.WrongWordCount(11), ExportKey.parse(elevenWords.toCharArray()))

        val unknownThird = valid.toMutableList().also { it[2] = "notindict" }.joinToString(" ")
        assertEquals(ExportKey.ParseResult.UnknownWord(3), ExportKey.parse(unknownThird.toCharArray()))

        val digitInWord = valid.toMutableList().also { it[4] = "word1" }.joinToString(" ")
        assertEquals(ExportKey.ParseResult.UnknownWord(5), ExportKey.parse(digitInWord.toCharArray()))

        // Flip only the 2 checksum bits at the bottom of the 10th word: guarantees a valid 10-word
        // dictionary phrase whose 128-bit payload is unchanged while its 2-bit checksum is wrong.
        val lastIndex = ExportKeyWords.INDEX_BY_WORD.getValue(valid[9])
        for (delta in 1..3) {
            val badLastWord = ExportKeyWords.WORDS[lastIndex xor delta]
            val badPhrase = (valid.take(9) + badLastWord).joinToString(" ")
            assertEquals(ExportKey.ParseResult.ChecksumMismatch, ExportKey.parse(badPhrase.toCharArray()))
        }
    }

    companion object {
        private fun sha256Hex(ascii: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(ascii.toByteArray(Charsets.US_ASCII))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xff
                sb.append("0123456789abcdef"[v ushr 4])
                sb.append("0123456789abcdef"[v and 0x0f])
            }
            return sb.toString()
        }

        private val BLOCKED_TERM_PREFIXES: Set<String> = (
            "002ffced01941f29 006734ecae4bdaf0 00922291f54934f6 00bcb1a0d51daba0 00cf40e8651fc26c " +
            "01f9f62e49267691 02e13f78c98173b7 02f335944607331a 040eebb9a759d424 0417cbceb2cd7370 " +
            "05023d4e2ebbc64a 051bb65e605acc7d 060897bcd192fdec 0635ec1e8a089be7 071b5e473350a73e " +
            "0774a0cf59726392 07cee94c20dc4c0b 07d0757d14f4ca09 09da4df5dc66f043 09f5a86741afd7ce " +
            "0af8c3a35ed8ba20 0b88ad84528edfcd 0c7da2f787fb79e8 0cf40733cfefd4a4 0cf5439e77fb1377 " +
            "0d88c0a8f43c89b9 0de581d6cc791f8a 0f58be9eb9ca1c58 10298260ccb8774a 1040bf64dd0a82ef " +
            "110196fe56a700d1 118d46799e5ec8b1 119bdef706e4df4b 12c49824f17f9223 134c43b657e53f4a " +
            "13b5c3659acf20e2 145e435aefb5d78b 14a0e1939e3562dc 15013186ce5267c4 150e3b91074a16d5 " +
            "15750f42521db043 166d5c532b65b194 16c133df0097b796 172fb3b117d54f6c 1761d7ffa78ebd32 " +
            "1795e61c5c48b6a6 1806df672c9984b7 181b889d2a796dd9 1a0fde2708f2fb36 1aa1a90926166dbf " +
            "1b7bd9d0523bbbbc 1c0249ab67b1adf6 1c5d8542d61db094 1c6197c568d7806e 1c7a1e44ea03e603 " +
            "1cb59865ba3ef393 1d04052869a9e407 1d86f0d7387594b6 1f13647f0b846910 1fdb4eb263e2c178 " +
            "1fe6c3a25f1ca16c 1ff90774e9bd8629 20e3e2849b67ebae 2173fff868dd0d8b 218656821670ae84 " +
            "221bb85fa5de6fb6 2224e2ad2ecd1396 2280ef87b6ffe410 236b44ea0a2380cc 23935fbdc83da7a7 " +
            "23ba472b199bc9b5 2541e544bf29de37 260274b6e50b55ed 28f2fb119cafa11e 29c7cfa1f38d4f63 " +
            "2bc84242a8ca0a6a 2c0d3a823ec8371c 2c15da82ac5886e3 2cc2f93f4cdb87f0 2d73f26c7d5cf745 " +
            "2db8e45d72151328 2eb2634a4bafe295 2ecfd47c5dc1a74c 2ef3c0ee05a9dade 2f2f5ecee28501c3 " +
            "30383b56915ae092 30418d235ff2ce29 3076a80cce29a764 30916b663da93aab 30bb8e37701fc217 " +
            "30efe0ea65b6cd6a 31f12e302e2a2b4d 3340ff740fa90509 33d080662b5b427d 34819d4f416339ec " +
            "3493fa587972dc1e 35304fd9cbdc407a 358b48f1bd8f943a 35d30debc87e8f78 36787380bb885e49 " +
            "369854f9a955f618 3735a46362b748fe 37d7a1c957011fdc 37e9f48eea21004f 383af5d5a98d59a6 " +
            "38d69e0b70909e17 3a897d208f6e3ca7 3c1d45828fc6c1a3 3d0ba28fd4dc7443 3ecc75cce4470866 " +
            "40697a3d198069f6 413bb986db9a7ce0 444ca7bbc7dd7bd2 4558a7886e2bbe31 456ab4c26f1ebbe1 " +
            "459d0aad7f18d8e3 45a72067cfea24c6 45c35b80fc0265f0 460c9c6c5c7457ec 46629ed4823010a2 " +
            "48062c1daabbe419 488fba0d09c6354d 48fa67ac9509b156 4932e52fab90a194 493c3d7569e0ed01 " +
            "4998e91fdf239274 4a618ff84c4d6381 4b230c1e07ae2d78 4bc9c78326d32d96 4d51268b29c989e5 " +
            "4d81cf288619c75b 4d94b6a436a46d08 4e14a715f0e3689e 4e31052897393e08 4e33d459b5ac5b2f " +
            "4f0175b296d8abcb 4f1cd29f9d25364c 4f28bd916e7788dd 4f4a11bf889b7b8f 528596e0248ee2de " +
            "538ebfc8754394a6 546e73fe9af46f84 54a7d56da2664ec9 54aff5b3480b1df3 55fdf6bb9d34c05e " +
            "57381ae6bf905888 5744314ffc2d4844 576a6096a61a3fad 57a74756488c5363 58c126ef74f3d739 " +
            "59abe58cc059f192 59edc2c38becd9f2 5d4f6653eb1be072 5dfa7ac6c9d5024f 5e83ed773547bb66 " +
            "5eb696b5c00a1330 5ed97d515db72e8e 5f4f085f63b13bd2 5f7c46475fa6a89b 5f92fbdeb966eea0 " +
            "5fc4619619dc8e30 6048fb1ffef1368f 60a73ec4edad3a97 6132c081c7df293e 61adfb7c890e3b13 " +
            "62ce022ffcd0023c 635991656ecc2a9e 63f0c63df091daa5 64c1556abdc08dd4 64e2923628dff310 " +
            "6585ab224b4e62b7 6645eec4c664f9c3 674c86ff46e7c897 67741ea9aa68a52a 68c34b792cef9323 " +
            "6959af921cc5c1c1 6a73ff9c50648f66 6bb74fa2492d5acf 6cbbcb93a78f93f0 6d5434bc56de67cf " +
            "6d648009f4cae3cc 6da6476489c72e96 6dee907b1ff5f8e7 6ece9147405979bb 6edf79db1004b680 " +
            "6f17c1185f9931b6 6fd9857bb214bf22 70b32ab48be46d6b 70ba21e6a5334478 70d29af3746797e2 " +
            "70d509b3cbee60e1 717740ec1800b843 72ef8082035465c3 735b29501eb89cbc 738911f4af1d334a " +
            "73b8a1899c199f4f 74c290b276454850 750246171f06cadc 75ca170d0b2ded3e 76902c208b590beb " +
            "78218afac49601c3 786a6605c9336c96 787e91a3d5de6c4a 78b2ee8d43a28b4f 79e00f7049cca94c " +
            "7b5255a91fa9feaa 7d5da30b56bd031a 7d6e09c72dfa9671 8003577a9ee1792f 8147e3ea26bfb556 " +
            "816bb99b07bf9fac 81954e527457fcd6 8216c082339a15f5 83137845eeb135a9 8355588276bc7247 " +
            "83bf974f3a67703d 84451d33a14550b0 85805bce7f8354e5 871765023e7eb63e 876ce357c0e18e73 " +
            "87aa04f433eddbc0 88b598ac8b13cc5e 88ea63c8cd175aa7 89435976aa0a2a05 89d3a1e0707cd58f " +
            "8a32a89f6b7baadd 8a5281086a77f434 8a8d73cb8d6852a2 8af79051445d0c71 8c479bdbcc03ad5b " +
            "8c888d6a28f1238a 8d1e50dc40bcec50 8d44f844e3fbe3fb 8e8cd40ca5b21276 8eba8712f0093068 " +
            "8ec0e22da61c1d24 91035d30af4caac9 9240b16eb7cdf401 972896c84c947861 975408868205c850 " +
            "97d99034c1243231 983c93e24d9b9234 989090a977fbe20d 98bd7d405e4e86c6 999252b0fdedd109 " +
            "9b9ad8926b86ec08 9c32e81c7b12c581 9c49b9f484eab272 9c87d579f0afb849 9c9ff200e76cf489 " +
            "9cfdc93354351aaf 9e2ae60782101de8 9e67372a6de24ed1 9ec4bd2c35fac28b 9f6b58bcf38169fa " +
            "a03c401a516db736 a05cacc112aab032 a252c403d61f7ae3 a390a676d4de8085 a3b41d7509ab0d4f " +
            "a3e94f9cf53d5669 a48e0c41d5b81874 a491fdbd852d0e63 a546a6ff04f40f40 a5bf0b6ab5db5967 " +
            "a5e7f0f56a562320 a60bb5db15579714 a650f664e4ab2766 a70df0c26a36b6a7 a71eb8826d33c79a " +
            "a749af75477df20b a778348f5829ad35 a7afbd40b6b44c7f a814da078c41a45d a8bfc8817337c731 " +
            "a8f58270c74df3a8 a91f180cfb0927d3 abe5fbdc20a75b78 ac56d1904f767aff ac7740af8908b793 " +
            "ad32fbdf1388d086 adfb5b339978b44e ae6f83a9a8be4576 aece4257d5ed0802 aed01b2f8ac4f2f5 " +
            "afabd27812662c33 b005f34baa8b201a b05653d80fd001cb b07a671a665caecb b18229c0570733f4 " +
            "b1938533755dfcab b1ead899a4699cbb b260941921e0a4ea b2b7e54a6417fb3e b31ba8e84dca26c3 " +
            "b3b83e5bcc632714 b40580363a86d2f2 b681d9e58406948d b71668b88bf90967 b78882452dc8c5f0 " +
            "b7d630e087311da9 b932d344f4ebef1a b9f9f225a5cb1906 ba9c8ca692d77a08 baf8ef033215ed3b " +
            "bb1101b9a35b9734 bb33abcd100c6390 bb4c46b1b92286ab bb6d3bbe837ed129 bbbaf0621be86810 " +
            "bc207919a6589036 bc47309da8abafb6 bcb9e72016b97f08 bd32582206650e51 be155d2d560e978f " +
            "be353ee5089f64e6 be42a08d6afea147 be7ffe838403660d be844c0d0c73c7b1 c0b199c55f3463cb " +
            "c2e8c45914295ec9 c2fe3cfe79276c49 c36c73c108b921da c38575074b2f235d c40d1fcda6a16005 " +
            "c4315567dde7cb85 c4f77782cb9acab3 c6c472dbfc4818f2 c733f75c56191e72 c775d913608f4366 " +
            "c789cc75b678ddca c8226d4ab7aee54a c92ab4198d2feb72 ca6befc80f2ab635 cab1277ba6818c27 " +
            "cd56116fb53f0325 ce8220727464cb4d cfa4e4b2c749d81e d0634e092e4de79a d12141a675b2acb3 " +
            "d150f30c5ce37d10 d17d9a40cf64899e d2ecaac7ebc0022a d2fb3ed1679bd906 d355753ef01a570e " +
            "d4c84fa36c8b04c7 d55705419761d1dc d6159f851b0961e4 d6d96aa11a737b3c d71deb5193605663 " +
            "d78debabb0a69b1d d8fbc3c8324df220 d92638726d8a25f9 d975541216c6c391 d98fa8a60931d9dc " +
            "db05e2f4dfa2c740 db0c2402c5768420 db12665275cf9aa3 dbabf246fa42f032 dce3e9536a3a7f84 " +
            "de5a6edf0386fca4 de86493c13d7d8ba dee75dd5f4988fca df524f3ed2660cc1 df5db4c0190f2c70 " +
            "df7bb1af660240eb dff5ee879def9122 e065fc702389e468 e14d1d5eb73b8ed6 e1e3c921bf891846 " +
            "e3c02baa20404ed6 e4762461c87eda84 e48b4016e2e66d67 e59b1a7f75f481b0 e661a12e0bff15d0 " +
            "e68364449a720776 e775ae9fce57c23f e7823775212fb699 e7c1810a83a9ae2f e86a66b12661aeaa " +
            "e9051f87e2542839 e98636a790200b90 ea005c1ffeb9877f ea72dfd351481387 ebcfc73d55515e3a " +
            "ec2afb0cd1307ded ed5d68bd61b93abb ef8b6d3ab571a7a4 f10f3e877b96f24b f195e3f23cb8d972 " +
            "f4e0ff2d4dc1c6a1 f8d34d5b4a2cbcad f952b55f8c462a41 fc53d56cf4976b26 fccab6d65e06c195 " +
            "fd6dd9dcc0c6516d fde84a82549fc0b1 febc16a3f2c2ac7c fff16679371d333c"
        ).split(' ').toSet()
    }
}
