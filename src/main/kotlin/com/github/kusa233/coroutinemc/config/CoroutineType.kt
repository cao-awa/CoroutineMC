package com.github.kusa233.coroutinemc.config

enum class CoroutineType {
    /** Everything on the server thread in vanilla order (safe mode). */
    MAIN,
    /** Dispatchers.Default — the only supported parallel dispatcher. */
    DEFAULT
}
