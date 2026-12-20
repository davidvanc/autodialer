package be.dhaeyer.autodialer

/** De brug naar het Rust-deel (libautodialer.so): één JSON-tekst erin, één eruit. */
object Native {
    init {
        System.loadLibrary("autodialer")
    }

    external fun send(path: String, request: String): String?
}
