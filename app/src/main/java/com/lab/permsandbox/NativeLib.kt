package com.lab.permsandbox

/**
 * Kotlin bridge to the C++ library in app/src/main/cpp/native-lib.cpp.
 */
object NativeLib {
    init {
        System.loadLibrary("native-lib")
    }

    /** Returns the lowercase SHA-256 hex digest of [path], or "" on failure. */
    external fun sha256OfFile(path: String): String

    /** Returns the size of [path] in bytes, or -1 on failure. */
    external fun fileSize(path: String): Long
}
