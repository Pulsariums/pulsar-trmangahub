package tr.pulsar.v3.engines.mangatr

/**
 * WASM vektör öz-denetimi (JUnit bağımlılığı yok).
 *
 * Kaynak: mtr_plan_vectors.json (24 vektör) ve
 * mtr_sign_vectors.json (37 vektör).
 * Çalıştırma: main + test sınıfları + kotlin-stdlib classpath'te iken bu dosyanın main'i.
 */
private data class PlanVector(val idx: Int, val tk: UInt, val ticket: String, val w: Int, val h: Int, val expected: IntArray)
private data class SignVector(val ticket: String, val ts: Long, val expected: UInt)

private val PLAN_VECTORS = listOf(
    PlanVector(0, 0u, "be896e92a49e0b0b28524e0461ac0976a3961be4e09c96e1", 320, 480, intArrayOf(203, 117, 1, 2, 0, 0, 203)),
    PlanVector(1, 1u, "e93bfed1818654c536eb8e188755c659601dd0305b4ec4c0", 360, 640, intArrayOf(180, 180, 1, 2, 0, 0, 180)),
    PlanVector(2, 255u, "b9cb668ddddb8f9c1ed0f261ebf6378daa514a410cce72bf", 480, 800, intArrayOf(240, 240, 1, 2, 0, 0, 240)),
    PlanVector(3, 4095u, "d6dd04dd5f7bf08026a2257180b429a6cb5ead96a38033cc", 540, 960, intArrayOf(270, 270, 2, 1, 0, 0, 270)),
    PlanVector(4, 49052u, "73e6f54663dccde6225e8a023cf96ce705cba917b4cdf17b", 720, 1280, intArrayOf(360, 360, 2, 1, 0, 0, 360)),
    PlanVector(5, 190086u, "085190fc76d11ebf36903c92b4822dca5ef8048b4e25dc66", 800, 1200, intArrayOf(400, 400, 3, 1, 1, 400, 0)),
    PlanVector(6, 123456789u, "c1cdf76be9aa2fe96978d65438424f91dc2fb24f2b33d442", 896, 1400, intArrayOf(500, 396, 3, 3, 1, 396, 0)),
    PlanVector(7, 2841697406u, "be896e92a49e0b0b28524e0461ac0976a3961be4e09c96e1", 898, 1400, intArrayOf(449, 449, 2, 2, 1, 449, 0)),
    PlanVector(8, 4294967295u, "e93bfed1818654c536eb8e188755c659601dd0305b4ec4c0", 1000, 1500, intArrayOf(500, 500, 2, 3, 1, 500, 0)),
    PlanVector(9, 0u, "b9cb668ddddb8f9c1ed0f261ebf6378daa514a410cce72bf", 1080, 1920, intArrayOf(540, 540, 2, 1, 0, 0, 540)),
    PlanVector(10, 1u, "d6dd04dd5f7bf08026a2257180b429a6cb5ead96a38033cc", 1280, 720, intArrayOf(640, 640, 2, 1, 0, 0, 640)),
    PlanVector(11, 255u, "73e6f54663dccde6225e8a023cf96ce705cba917b4cdf17b", 1440, 2560, intArrayOf(392, 1048, 1, 2, 0, 0, 392)),
    PlanVector(12, 4095u, "085190fc76d11ebf36903c92b4822dca5ef8048b4e25dc66", 1600, 900, intArrayOf(645, 955, 1, 2, 0, 0, 645)),
    PlanVector(13, 49052u, "c1cdf76be9aa2fe96978d65438424f91dc2fb24f2b33d442", 1600, 1234, intArrayOf(800, 800, 1, 2, 0, 0, 800)),
    PlanVector(14, 190086u, "be896e92a49e0b0b28524e0461ac0976a3961be4e09c96e1", 1920, 1080, intArrayOf(1150, 770, 1, 1, 1, 770, 0)),
    PlanVector(15, 123456789u, "e93bfed1818654c536eb8e188755c659601dd0305b4ec4c0", 2048, 1536, intArrayOf(589, 1459, 3, 1, 1, 1459, 0)),
    PlanVector(16, 2841697406u, "b9cb668ddddb8f9c1ed0f261ebf6378daa514a410cce72bf", 750, 1334, intArrayOf(519, 231, 2, 2, 1, 231, 0)),
    PlanVector(17, 4294967295u, "d6dd04dd5f7bf08026a2257180b429a6cb5ead96a38033cc", 828, 1792, intArrayOf(414, 414, 3, 3, 1, 414, 0)),
    PlanVector(18, 0u, "73e6f54663dccde6225e8a023cf96ce705cba917b4cdf17b", 1170, 2532, intArrayOf(585, 585, 2, 1, 0, 0, 585)),
    PlanVector(19, 1u, "085190fc76d11ebf36903c92b4822dca5ef8048b4e25dc66", 1242, 2688, intArrayOf(621, 621, 1, 1, 0, 0, 621)),
    PlanVector(20, 255u, "c1cdf76be9aa2fe96978d65438424f91dc2fb24f2b33d442", 1536, 2048, intArrayOf(768, 768, 3, 1, 0, 0, 768)),
    PlanVector(0, 4095u, "be896e92a49e0b0b28524e0461ac0976a3961be4e09c96e1", 2560, 1440, intArrayOf(1520, 1040, 1, 2, 0, 0, 1520)),
    PlanVector(1, 49052u, "e93bfed1818654c536eb8e188755c659601dd0305b4ec4c0", 3840, 2160, intArrayOf(2866, 974, 2, 1, 0, 0, 2866)),
    PlanVector(2, 190086u, "b9cb668ddddb8f9c1ed0f261ebf6378daa514a410cce72bf", 600, 900, intArrayOf(222, 378, 3, 3, 0, 0, 222)),
)

private val SIGN_VECTORS = listOf(
    SignVector("65a8fe3a015c9fbbed6d045fd1809faa86d28356", 1732853132L, 4258270028u),
    SignVector("2424db062133b92ec73f6b286b6e5ce2a8154e0c94", 1881383198L, 936880940u),
    SignVector("5debaf32009ef2ff873a46c76e4518b1a35d9811ad46", 1738492310L, 2743411794u),
    SignVector("22d7207755ac1d4a6c2772fb5b4b309c46b1c97688f095", 1808437918L, 1543578705u),
    SignVector("2b5d6d67a21075c91408ddfb53bda113a7dc5ffbf1370945", 1862298741L, 77424056u),
    SignVector("6329c204f66c24d0a1482895de4b99fea055649c3ad2319797", 1857124535L, 1233569302u),
    SignVector("f41eee6d599365d3568394a13f01b444999e55f71365ece8b8a2", 1703706104L, 693853866u),
    SignVector("2d6903a8464dab58158c305b8e1ecb3ae8d945b3bc15f3f8e4e8ec", 1875052883L, 1381797247u),
    SignVector("0a6c09053ca7f09c750fef27cc794a3e077703b2d81dd76528c4126f", 1885382879L, 1046224473u),
    SignVector("96c227fb991df4c3870b942d9eb1b0d3e054af9781254f8f486df198c7", 1795200931L, 3811216710u),
    SignVector("eabc8146a45b58081019fa61a76ef5021e110bacb99171329aa82f65a76d", 1783342348L, 1444577807u),
    SignVector("4412dd6b0f7967fe0b6d34beea0a3f2900b98adf547a055bae8558ddebe3c1", 1726323106L, 1599024937u),
    SignVector("3be4304fc8d724ee4e9f2eb2b41167e0ebc97f243d3af1991372226ea46eed8d", 1875151488L, 2793509497u),
    SignVector("4358c65857bcd1aacea97a6a0d6e33f3e209fc86", 1860104260L, 3931764542u),
    SignVector("7a587325464bec58549ebf5fe0b5285d6aa59c249a", 1860858827L, 4030408610u),
    SignVector("7553a865869a53e9baeb0b0f9bcea94c914ccc55349e", 1858364522L, 3083780476u),
    SignVector("c517e5fbac5b660a6d5e818ea61cb24d95ae25bdd89d1c", 1771957605L, 351706273u),
    SignVector("41400cb3af1e15c4a444aeb157409a79f4ff1087e5898d0c", 1858177089L, 476119621u),
    SignVector("c4d2fdb6f4f19410c89f10c97653b5947ff78996ace33a3ebe", 1727734369L, 685715008u),
    SignVector("2c8a98c790c7ad09dbde9120b89f847a6a0bd20372b7767f42bb", 1773031505L, 1670433748u),
    SignVector("20bcaecf389526f0665414e5530ace4d97f9acf6f2857d0607ba34", 1820201687L, 930779523u),
    SignVector("04a1d089a2becc26638680d3fc1a9d8791fa37953e1155e4e3176e6e", 1826167738L, 2242141649u),
    SignVector("cc046a49cad4aaf2fe76ad166011f567f565463949eda8258d2d77ed47", 1881692870L, 176592648u),
    SignVector("17653c660c0e74d43cba91bf6169e4b581107130334b127ef790f02e4eee", 1766195321L, 2648448624u),
    SignVector("e3d5cacc9f111778be4997eb70c1d8821e2c86794eed5fd048b2df19c4fc7c", 1877252898L, 3336455336u),
    SignVector("396b9db6fa997e38ed16403117aef3df0403cc78067b5a6747520f5def4f04fb", 1872544914L, 3234645037u),
    SignVector("0c420eb522888c30702a0abdd46e35b7de8d750a", 1843608710L, 1956366288u),
    SignVector("bf1c1c313d153ec75dd82238061d5a418311e4b8ad", 1797037051L, 2557046154u),
    SignVector("236cb4d144852604a38242ab50eca44ab2871f45163b", 1756242946L, 3175139657u),
    SignVector("418e94da8f51c48753afda48b8e68c0d90eaf8f7575539", 1851610526L, 2042523301u),
    SignVector("1901c72a377fa3410f0a9a5216e4fb7b09a6252d6fd7d43fc6", 1L, 1821892566u),
    SignVector("77ea90c7e0709b9c73c0334c1182fe573b903a383b3ccc96dc", 9L, 3457575900u),
    SignVector("2ce0896a4bf7531e9e50fc4d359a31a3f153ee74a26513169c", 10L, 1423498729u),
    SignVector("d26e18177cce2605a3dcd22d18000bec603204fc84dc2d3201", 99L, 3971416818u),
    SignVector("b6dc8c75725a92b52fd8fe599f76ea1f4c91e30fc69dbefcac", 100L, 223225383u),
    SignVector("1370103288505761c70ca694dabf088a34696b64d2df68f645", 12345L, 2371873558u),
    SignVector("ed3831f31ab3e0c8341be673bf5f7173ab9127bdcd8a93a814", 2147483647L, 2947193158u),
)

fun main() {
    var planOk = 0
    for (v in PLAN_VECTORS) {
        val got = MtrWasm.mtrPlan(v.idx, v.tk, v.ticket, v.w, v.h)
        if (got.contentEquals(v.expected)) {
            planOk++
        } else {
            println("PLAN MISMATCH idx=${v.idx} w=${v.w} got=${got.joinToString(",")} want=${v.expected.joinToString(",")}")
        }
    }
    var signOk = 0
    for (v in SIGN_VECTORS) {
        val got = MtrWasm.mtrSign(v.ticket, v.ts)
        if (got == v.expected) {
            signOk++
        } else {
            println("SIGN MISMATCH ts=${v.ts} got=$got want=${v.expected}")
        }
    }
    println("PLAN=$planOk/${PLAN_VECTORS.size} SIGN=$signOk/${SIGN_VECTORS.size}")
    if (planOk != PLAN_VECTORS.size || signOk != SIGN_VECTORS.size) kotlin.system.exitProcess(1)
}
