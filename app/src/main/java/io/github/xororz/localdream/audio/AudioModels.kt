package io.github.xororz.localdream.audio

enum class AudioModelType(val wireName: String) { ASR("asr"), TTS("tts"), PHONEMES("phonemes") }

/** One file of an audio model, as published at [AudioModelSpec.revision]. */
data class AudioModelFile(
    val path: String,
    val size: Long,
    val sha256: String,
    // Comes out of the model's archive, not from its repository.
    val packed: Boolean = false,
    // Where it is if not in the model's repository: `repository/resolve/revision`,
    // or the address of a folder outside Hugging Face.
    val source: String? = null,
) {
    /** Its address, if that does not depend on where Hugging Face is reached. */
    val ownUrl: String? get() = source?.takeIf { it.startsWith("https://") }?.let { "$it/$path" }
}

/**
 * One archive (tar.bz2) that holds the packed files of a model under [root],
 * for what is not published file by file.
 */
data class AudioModelArchive(val url: String, val size: Long, val sha256: String, val root: String)

/**
 * A model the app can download and run. The file list is pinned to one
 * published revision, so what is downloaded is exactly what was tested and a
 * later upload to the same repository cannot change it.
 */
data class AudioModelSpec(
    val id: String,
    val type: AudioModelType,
    val name: String,
    val developer: String,
    val version: String,
    val format: String,
    val backend: String,
    val license: String,
    val repository: String,
    val revision: String,
    // Free memory needed to load the model and run one request, as measured.
    val requiredMemoryBytes: Long,
    val files: List<AudioModelFile>,
    // Other names the OpenAI routes take: those the same models have in Edge
    // Gallery, so that its clients only need a new address.
    val aliases: List<String> = emptyList(),
    val archive: AudioModelArchive? = null,
    // Runs on the NPU of one kind of chip, see AudioNpu.
    val npu: Boolean = false,
    // Of a phoneme model: what it puts out, and how many numbers per frame.
    val outputs: Map<String, Int> = emptyMap(),
) {
    /** Size on the device. */
    val totalBytes: Long = files.sumOf { it.size }

    /** Size of the download. */
    val downloadBytes: Long = (archive?.size ?: 0) + files.filter { !it.packed }.sumOf { it.size }

    /** Folder under `models/audio/`. */
    val folder: String = "${type.wireName}/${id.removeSuffix("-npu")}" + if (npu) "-npu" else ""

    fun url(baseUrl: String, file: AudioModelFile): String = file.ownUrl ?: "${baseUrl.trimEnd('/')}/${file.source ?: "$repository/resolve/$revision"}/${file.path}"
}

object AudioModels {
    private const val MB = 1024L * 1024
    private const val PARAKEET_NPU_FOLDER = "sherpa-onnx-qnn-SM8750-binary-parakeet-tdt-0.6b-v2-20s-transducer"

    val PARAKEET = AudioModelSpec(
        id = "parakeet",
        type = AudioModelType.ASR,
        name = "Parakeet TDT 0.6B",
        developer = "NVIDIA",
        version = "v2 (English)",
        format = "ONNX int8",
        backend = "CPU · arm64-v8a",
        license = "CC BY 4.0",
        repository = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        revision = "c71fb9dd741f3f98f5149db796c59affd29341f3",
        aliases = listOf("Parakeet TDT 0.6B ASR"),
        requiredMemoryBytes = 1200 * MB,
        files = listOf(
            AudioModelFile("decoder.int8.onnx", 7_257_753L, "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41"),
            AudioModelFile("encoder.int8.onnx", 652_282_309L, "928beda4b0aeebed5f577a60d7047a798228073fc3d32782ed3e7526f5760353"),
            AudioModelFile("joiner.int8.onnx", 1_739_080L, "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428"),
            AudioModelFile("tokens.txt", 9_384L, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d"),
        ),
    )

    /**
     * The same model compiled for the Hexagon NPU of the Snapdragon 8 Elite
     * (SM8750). It hears 20 s at a time, as long as the pieces
     * [PcmAudioCodec.split] makes. The checksum of the archive is the
     * published one.
     *
     * Only the encoder runs on the NPU. The decoder and the joiner, small but
     * run for every word, are those of [PARAKEET] and run on the CPU: on the
     * NPU each run waits for its turn when an image is being made, which took
     * a transcription from 0.5 s to 12 s on a Galaxy S25 Ultra.
     */
    val PARAKEET_NPU_SM8750 = PARAKEET.copy(
        format = "QNN context binary + ONNX int8",
        backend = "NPU + CPU · Snapdragon 8 Elite (SM8750)",
        npu = true,
        archive = AudioModelArchive(
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary-2/" +
                "$PARAKEET_NPU_FOLDER.tar.bz2",
            size = 438_382_229L,
            sha256 = "0e6e0f834bec0b86e6231937a714e5bc7f7d927b2ccd77f4270255714761782c",
            root = PARAKEET_NPU_FOLDER,
        ),
        // Not measured on a phone: the size of the files and room to work.
        requiredMemoryBytes = 1000 * MB,
        files = listOf(
            AudioModelFile("decoder.int8.onnx", 7_257_753L, "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41"),
            AudioModelFile("joiner.int8.onnx", 1_739_080L, "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428"),
            AudioModelFile("encoder.bin", 622_264_320L, "fa32d7bd70a7b5fc7efaad43b651590e11d318d7b8f2347b1315e4055eff13ab", packed = true),
            AudioModelFile("tokens.txt", 9_384L, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d", packed = true),
        ),
    )

    /**
     * The model itself is the original one. The int8 version, a third of the
     * size, takes three times as long: its convolutions are quantized in a way
     * that ONNX Runtime has no fast code for. On a Galaxy S25 Ultra it was
     * slower than speech. All other files are the same for both.
     */
    val KOKORO = AudioModelSpec(
        id = "kokoro",
        type = AudioModelType.TTS,
        name = "Kokoro 82M",
        developer = "hexgrad",
        version = "v1.0 (English)",
        format = "ONNX fp32",
        backend = "CPU · arm64-v8a",
        license = "Apache 2.0",
        repository = "csukuangfj/kokoro-int8-multi-lang-v1_0",
        revision = "d384ef19c482b7ada4a247f3441a652c9c3a7c87",
        aliases = listOf("Kokoro 82M (TTS)"),
        requiredMemoryBytes = 900 * MB,
        // Only what English needs: the repository also has the dictionaries of
        // every other espeak-ng language and a Chinese front end.
        files = listOf(
            AudioModelFile("LICENSE", 11_358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
            AudioModelFile("espeak-ng-data/en_dict", 166_944L, "71bd330ba8a2e3e8076e631508208ef49449d6147c17b7bd2b4b1e1468292e35"),
            AudioModelFile("espeak-ng-data/intonations", 2_040L, "3f8af65fd3eda9759a10f021d61361c120871f463515229c925995c7f90918cc"),
            AudioModelFile("espeak-ng-data/lang/gmw/en", 140L, "4605d5330801de3641c6e366d15f129ea1f5ffbce8722642aba01ace07ab9c83"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-029", 335L, "faeb8cb201056775f733acbd908c66555fe57bf01cb063920f178f389cbf85d3"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-GB-scotland", 295L, "1ce4282c1f4385dbaf0035e799b2ab1ee9e9a3ab4829100594a3047727b52353"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-GB-x-gbclan", 238L, "2040e176f1f7f27bdce81c32d7e2b1662449d54d264afd3c0ed871b8e42b6e46"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-GB-x-gbcwmd", 188L, "927a5ab891c65b30b4426b151d1623a01024f6b773a38497ba1c90cd77a95747"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-GB-x-rp", 249L, "d0625af7f58561b1b8cf96fd7f93eee6553bcb3eadb9020ae0757bf96e5115e5"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-US", 257L, "41534c2a22df5dd4f1052ff9e1a33a3ea7bff5a26b5c02bdad5ba8ddb7524704"),
            AudioModelFile("espeak-ng-data/lang/gmw/en-US-nyc", 271L, "e8ee9168376d1f7d9e7dcda7c4644c36c529a8bea816e6380895364db46ea2e3"),
            AudioModelFile("espeak-ng-data/phondata", 550_424L, "4e0288957874029a8c3c9f41a8f517ad4bf18127046decbdd4b9d1d6807ce3a3"),
            AudioModelFile("espeak-ng-data/phondata-manifest", 21_821L, "7b387af0702c7cf0b61f0bead68feded0bd8e1620729b0b252e76acbc30d3813"),
            AudioModelFile("espeak-ng-data/phonindex", 39_074L, "3ca7b8fa3b42624e4b0f152707e7a39245fce569aa99ea47c055d9e622fcf0c4"),
            AudioModelFile("espeak-ng-data/phontab", 55_796L, "886f3fa402cb0ba73d483aa8ad000af47a6b7cc06293c75a97913fba68a530f6"),
            AudioModelFile("lexicon-us-en.txt", 5_956_885L, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
            AudioModelFile(
                "model.onnx",
                325_560_556L,
                "b40f62b166ac8164b0627ef48a0b358eda0985e272fb03ef5252e7206305da11",
                source = "csukuangfj/kokoro-multi-lang-v1_0/resolve/8da34122463e59320677a45b8b86ff182ba07c82",
            ),
            AudioModelFile("tokens.txt", 687L, "6ebb6bb288f20f3ae8d004d3c2ca27697da27c037d75e81a60e2a6a663f95425"),
            AudioModelFile("voices.bin", 28_200_960L, "1c5a5b983d3d50d8586d437a51f3faa2da7919ce76a013c081e65671a3447c29"),
        ),
    )

    private const val PHONEMES = 392
    private const val HIDDEN = 1024

    /**
     * For scoring pronunciation: how likely each phoneme is, 50 times a second,
     * and what the 20th layer makes of the sound.
     */
    val OPENPRONOUNCE = AudioModelSpec(
        id = "openpronounce-fp16",
        type = AudioModelType.PHONEMES,
        name = "OpenPronounce (CPU)",
        developer = "OpenPronounce",
        version = "wav2vec2-base-phones-en",
        format = "ONNX fp32",
        backend = "CPU · arm64-v8a",
        license = "AGPL 3.0",
        repository = "OpenPronounce/wav2vec2-base-phones-en",
        revision = "2e12ec2f203c8bf6019647add921482fa593da21",
        requiredMemoryBytes = 1200 * MB,
        files = listOf(
            AudioModelFile("onnx/model.onnx", 382_187_648L, "cd4526ba4acf63f80d287debf3c838e9c252fe99155e15e7f189fb4bdd6ef0f2"),
        ),
        outputs = mapOf("logits" to PHONEMES, "hidden20" to HIDDEN),
    )

    /**
     * The same model compiled by tools/phoneme-npu for the NPU of the
     * Snapdragon 8 Elite, for 3, 5, 10 and 15 s of sound. A newer version of
     * the model has to be compiled and published anew.
     *
     * A model of its own rather than a variant, so that both can be there at
     * once and compared.
     */
    val OPENPRONOUNCE_NPU_SM8750 = OPENPRONOUNCE.copy(
        id = "openpronounce-fp16-npu",
        name = "OpenPronounce (NPU)",
        format = "QNN context binary fp16",
        backend = "NPU · Snapdragon 8 Elite (SM8750)",
        npu = true,
        // Not measured on a phone: the size of the file and room to work.
        requiredMemoryBytes = 600 * MB,
        files = listOf(
            AudioModelFile(
                "model.bin",
                327_737_344L,
                "71479aa8b25dd3375a8e50c192b7e747a8b9571f056639d4fd675e5b1c2d076d",
                source = "https://github.com/Huydx90/local-dream/releases/download/openpronounce-npu-sm8750-v1",
            ),
        ),
    )

    /**
     * The model that Glosso scores pronunciation with, trained by Facebook for
     * many languages. In fp32 although its name says otherwise, which is what
     * clients call it: ONNX Runtime refuses the fp16 file on processors that
     * compute in fp16, as it has no Gelu for that, and on others it needs as
     * much memory.
     */
    val GLOSSO = AudioModelSpec(
        id = "glosso-fp16",
        type = AudioModelType.PHONEMES,
        name = "Glosso (CPU)",
        developer = "Facebook",
        version = "wav2vec2-lv-60-espeak-cv-ft",
        format = "ONNX fp32",
        backend = "CPU · arm64-v8a",
        license = "Apache 2.0",
        repository = "onnx-community/wav2vec2-lv-60-espeak-cv-ft-ONNX",
        revision = "c69750f5043e5e1f8a71ab95dd3b98338c280c92",
        requiredMemoryBytes = 2400 * MB,
        files = listOf(
            AudioModelFile("onnx/model.onnx", 1_264_009_987L, "93265694093f5f91497181ed9d7791f43bc818d2e23c46caf988fd9b8b1a1fba"),
        ),
        outputs = mapOf("logits" to PHONEMES),
    )

    /** As [OPENPRONOUNCE_NPU_SM8750], of the other model. The NPU computes in fp16. */
    val GLOSSO_NPU_SM8750 = GLOSSO.copy(
        id = "glosso-fp16-npu",
        name = "Glosso (NPU)",
        format = "QNN context binary fp16",
        backend = "NPU · Snapdragon 8 Elite (SM8750)",
        npu = true,
        // Not measured on a phone: the size of the file and room to work.
        requiredMemoryBytes = 1300 * MB,
        files = listOf(
            AudioModelFile(
                "model.bin",
                743_817_216L,
                "9c61f610fc84e488fef1e7be7c0e64cd023b5ac532955ede3fedec9f6d7830ef",
                source = "https://github.com/Huydx90/local-dream/releases/download/glosso-npu-sm8750-v1",
            ),
        ),
    )

    val ALL = listOf(PARAKEET, KOKORO, OPENPRONOUNCE, GLOSSO)

    /**
     * What to offer; of models with the same id the first one that works is
     * used. Without [phonemes] the app was built without the code for these.
     */
    fun forDevice(npu: Boolean, phonemes: Boolean = true): List<AudioModelSpec> = (if (npu) listOf(PARAKEET_NPU_SM8750, OPENPRONOUNCE_NPU_SM8750, GLOSSO_NPU_SM8750) + ALL else ALL).filter { phonemes || it.type != AudioModelType.PHONEMES }
}
