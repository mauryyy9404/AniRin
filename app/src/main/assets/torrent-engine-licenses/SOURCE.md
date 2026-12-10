# Torrent Player Rust engine

AniZen includes the unmodified arm64-v8a libengine.so from
Torrent Player v2.6.0. The corresponding source is available under
[engine-rs in v2.6.0](https://github.com/karmugilen/torrent-player/tree/v2.6.0/engine-rs).
The original binary is in the [v2.6.0 release APK](https://github.com/karmugilen/torrent-player/releases/tag/v2.6.0).

- APK SHA-256 `28531F8A550D7AD6B376B41872E70DB75D5659D3976A3B4CB329C50418C9E08A`
- APK signing certificate SHA-256 `B26E9A22C1A40C5F8BD2BB5BA9E8639F7835C1CA986E9607E240BEEDDBD9F71F`
- libengine.so SHA-256 `6B4D50AE1CC4F02A29D001DDD6D3F7929B13AC862AB2D962A355C3C9885F2857`

See MPL-2.0.txt, NOTICE.md and rust-dependencies.txt for licensing details.

The TV variants also contain an `armeabi-v7a` library built
from the same v2.6.0 tag. For this target, `wt-storage/src/extent.rs` uses
`libc::pread64`, and `wt-storage/src/sparse.rs` uses `libc::lseek64` and
`libc::fallocate64`, preserving the original 64-bit offsets on Android ARMv7.
It was built with the Cargo lockfile, Rust 1.100.1, Android NDK 26.1.10909125,
target `armv7-linux-androideabi`, Android API 26, release LTO disabled and eight
codegen units.

The [ARMv7 source changes](armv7-offsets.patch) are available under MPL-2.0.
Apply them to the upstream v2.6.0 source with `git apply armv7-offsets.patch`
from the upstream repository root before building the ARMv7 target.

- TV ARMv7 libengine.so SHA-256 `44077507D60DE24BBDCA3B35AA1F903637C4EF20AC3670D99A43F2C4D6CA20BE`
