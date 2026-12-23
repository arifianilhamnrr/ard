//! Builds moonlight-common-c (GPL-3.0, the Sunshine / GameStream streaming protocol) into libard_core.
//!
//! Its `Pairing.c` and `PlatformCrypto.c` are left out: pairing is done in Kotlin and the handful of
//! crypto primitives the stream needs are implemented in Rust (`src/moonlight/crypto.rs`), so no
//! OpenSSL or mbedTLS has to be cross-compiled.

use std::path::PathBuf;

fn main() {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let root = manifest.join("../../third_party/moonlight-common-c");
    assert!(
        root.join("src/Limelight.h").exists() && root.join("enet/protocol.c").exists(),
        "moonlight-common-c is missing; run `git submodule update --init --recursive`"
    );
    println!("cargo:rerun-if-changed=src/moonlight/shim.c");
    println!("cargo:rerun-if-changed={}", root.join("src").display());

    let mut build = cc::Build::new();
    build
        .include(root.join("src"))
        .include(root.join("enet/include"))
        .include(root.join("nanors"))
        .include(root.join("nanors/deps"))
        .include(root.join("nanors/deps/obl"))
        .define("NDEBUG", None)
        .define("_GNU_SOURCE", None)
        .opt_level(2)
        .warnings(false);

    // What enet's CMake would detect; all present on Android and Linux.
    for flag in [
        "HAS_SOCKLEN_T",
        "HAS_FCNTL",
        "HAS_IOCTL",
        "HAS_POLL",
        "HAS_GETNAMEINFO",
        "HAS_GETADDRINFO",
        "HAS_INET_PTON",
        "HAS_INET_NTOP",
        "HAS_MSGHDR_FLAGS",
    ] {
        build.define(flag, "1");
    }

    let sources = std::fs::read_dir(root.join("src")).expect("read moonlight-common-c/src");
    for entry in sources {
        let path = entry.unwrap().path();
        let name = path.file_name().unwrap().to_string_lossy().into_owned();
        if name.ends_with(".c") && name != "Pairing.c" && name != "PlatformCrypto.c" {
            build.file(path);
        }
    }
    for file in ["callbacks", "compress", "host", "list", "packet", "peer", "protocol", "unix"] {
        build.file(root.join(format!("enet/{file}.c")));
    }
    for file in ["rs.c", "deps/obl/oblas_common.c", "deps/obl/oblas_lite.c"] {
        build.file(root.join("nanors").join(file));
    }
    build.file("src/moonlight/shim.c");
    build.compile("moonlight");
}
