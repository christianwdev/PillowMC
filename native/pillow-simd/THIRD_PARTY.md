# Third-Party Native Sources

`build.ps1` downloads, verifies by SHA-256, and compiles the following pinned upstream release tarballs into the gitignored `.tools/native-third-party/` cache (instead of vendoring ~32k lines of upstream C sources into Git).

Their full upstream redistribution notices are bundled inside every `26.x` server JAR under `META-INF/pillow-native/licenses/`.

| Library | Version | License | Upstream Tarball | Pinned SHA-256 |
|---|---|---|---|---|
| **libdeflate** | `v1.27` | MIT | `https://github.com/ebiggers/libdeflate/archive/refs/tags/v1.27.tar.gz` | `BA2050017BE82BAC2B18B0BB0E27F1991FC2365CBE5AD5582E05371C617AB1CB` |
| **Mbed TLS** | `3.6.8` (LTS) | Apache-2.0 (elected from dual Apache-2.0 / GPL-2.0-or-later) | `https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.8/mbedtls-3.6.8.tar.bz2` | `BC54B818E87F49C0B3281DD85D24ADAEDE0E63B4E822E3FBD49C005A38B9595B` |
