fn main() {
    #[cfg(target_os = "linux")]
    build_linux();

    #[cfg(target_os = "macos")]
    build_macos();
}

#[cfg(target_os = "linux")]
fn build_linux() {
    println!("cargo:rerun-if-changed=src/linux/vaapi_enc.c");
    println!("cargo:rerun-if-changed=src/linux/audio.c");
    println!("cargo:rerun-if-changed=src/linux/camera_dec.c");

    let libs = [
        "libavcodec",
        "libavutil",
        "libswscale",
        "libva",
        "libva-drm",
        "libdrm",
        "gbm",
        "xkbcommon",
        "libpulse-simple",
        "libpulse",
        "opus",
    ];

    let mut build = cc::Build::new();
    build.file("src/linux/vaapi_enc.c");
    build.file("src/linux/audio.c");
    build.file("src/linux/camera_dec.c");
    build.flag_if_supported("-O3");
    build.flag_if_supported("-Wall");
    build.flag_if_supported("-Wno-unused-parameter");

    for lib in libs {
        let probe = pkg_config::Config::new()
            .probe(lib)
            .unwrap_or_else(|e| panic!("Missing system library {lib}: {e}"));
        for inc in probe.include_paths {
            build.include(inc);
        }
    }

    build.compile("ard_vaapi_enc");
}

#[cfg(target_os = "macos")]
fn build_macos() {
    println!("cargo:rerun-if-changed=src/macos/mac_backend.m");

    let mut build = cc::Build::new();
    build.file("src/macos/mac_backend.m");
    build.flag("-fobjc-arc");
    build.flag("-O3");
    build.flag("-Wall");
    build.flag("-Wno-unused-parameter");
    build.compile("ard_mac_backend");

    for fw in [
        "Foundation",
        "AppKit",
        "CoreGraphics",
        "CoreMedia",
        "CoreMediaIO",
        "CoreVideo",
        "CoreAudio",
        "AudioToolbox",
        "VideoToolbox",
        "ScreenCaptureKit",
        "SystemExtensions",
        "ApplicationServices",
        "IOSurface",
    ] {
        println!("cargo:rustc-link-lib=framework={fw}");
    }
}
