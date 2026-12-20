use std::env;

fn main() {
    println!("cargo:rerun-if-changed=src/bindgen_bundled_version.rs");
    println!("cargo:rerun-if-env-changed=LIBSQLITE3_FLAGS");
    println!("cargo:rerun-if-env-changed=SQLCIPHER_LIB_DIR");

    if !cfg!(feature = "bundled-sqlcipher") {
        panic!(
            "Lattice's vendored libsqlite3-sys only supports the bundled-sqlcipher \
             feature (SQLCipher + LibTomCrypt). Enable rusqlite's bundled-sqlcipher feature."
        );
    }

    let source_dir = sqlcipher_src::source_dir();
    let include_dir = source_dir.join("libtomcrypt/headers");

    let mut build = cc::Build::new();
    build
        .file(source_dir.join(sqlcipher_src::SOURCE_FILE))
        .include(source_dir)
        .include(&include_dir)
        // SQLCipher core configuration (mirrors libsqlite3-sys bundled-sqlcipher).
        .flag("-DSQLITE_CORE")
        .flag("-DSQLITE_DEFAULT_FOREIGN_KEYS=1")
        .flag("-DSQLITE_ENABLE_API_ARMOR")
        .flag("-DSQLITE_ENABLE_COLUMN_METADATA")
        .flag("-DSQLITE_ENABLE_DBSTAT_VTAB")
        .flag("-DSQLITE_ENABLE_FTS3")
        .flag("-DSQLITE_ENABLE_FTS3_PARENTHESIS")
        .flag("-DSQLITE_ENABLE_FTS5")
        .flag("-DSQLITE_ENABLE_JSON1")
        .flag("-DSQLITE_ENABLE_LOAD_EXTENSION=1")
        .flag("-DSQLITE_ENABLE_RTREE")
        .flag("-DSQLITE_ENABLE_STAT4")
        .flag("-DSQLITE_SOUNDEX")
        .flag("-DSQLITE_THREADSAFE=1")
        .flag("-DSQLITE_USE_URI")
        .flag("-DHAVE_USLEEP=1")
        .flag("-DHAVE_ISNAN")
        .flag("-DSQLITE_HAS_CODEC")
        .flag("-DSQLITE_TEMP_STORE=2")
        .flag("-DSQLITE_EXTRA_INIT=sqlcipher_extra_init")
        .flag("-DSQLITE_EXTRA_SHUTDOWN=sqlcipher_extra_shutdown")
        .flag("-DHAVE_STDINT_H=1")
        .flag("-DSQLCIPHER_CRYPTO_LIBTOMCRYPT")
        // LibTomCrypt: only the primitives SQLCipher needs.  Keep this list in
        // sync with crates/store/src/sqlcipher.rs (provider contract).
        .flag("-DLTC_SOURCE")
        .flag("-DLTC_NOTHING")
        .flag("-DLTC_RIJNDAEL")
        .flag("-DLTC_CBC_MODE")
        .flag("-DLTC_SHA1")
        .flag("-DLTC_SHA256")
        .flag("-DLTC_SHA512")
        .flag("-DLTC_HMAC")
        .flag("-DLTC_PKCS_5")
        .flag("-DLTC_FORTUNA")
        .flag("-DLTC_DEVRANDOM")
        .flag("-DLTC_TRY_URANDOM_FIRST")
        .flag("-DLTC_RNG_GET_BYTES")
        .flag("-DLTC_HASH_HELPERS")
        .flag("-DLTC_NO_TEST")
        .warnings(false);

    if cfg!(target_os = "android") {
        // Android has no writable temp directory inherited from the C runtime.
        build.flag("-DSQLITE_TEMP_STORE=3");
    }
    if cfg!(not(target_os = "windows")) {
        build.flag("-DHAVE_LOCALTIME_R");
    }
    if cfg!(target_feature = "neon") || cfg!(target_arch = "aarch64") {
        // LibTomCrypt has portable C fallbacks; no hand-written asm is compiled.
    }
    if let Ok(flags) = env::var("LIBSQLITE3_FLAGS") {
        for extra in flags.split_whitespace() {
            if extra.starts_with("-D") || extra.starts_with("-U") {
                build.flag(extra);
            } else if extra.starts_with("SQLITE_") {
                build.flag(format!("-D{extra}"));
            } else {
                panic!("Don't understand {extra} in LIBSQLITE3_FLAGS");
            }
        }
    }

    // SQLCipher's amalgamation includes every header it needs.  LibTomCrypt is
    // compiled as separate translation units, as upstream expects.
    for source in sqlcipher_src::LIBTOMCRYPT_SOURCES {
        let path = source_dir.join(source);
        println!("cargo:rerun-if-changed={}", path.display());
        build.file(path);
    }
    println!("cargo:rerun-if-changed={}", source_dir.join(sqlcipher_src::SOURCE_FILE).display());
    println!("cargo:include={}", source_dir.display());

    build.compile("sqlcipher");
}
