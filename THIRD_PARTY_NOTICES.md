# Third-party notices

This file identifies major third-party components included in or used to build NSSC Player. Each component retains its own licence. The project-level MIT licence does not replace or override these terms.

## BTstack

- Project: https://github.com/bluekitchen/btstack
- Pinned submodule commit: `9edb5d82ea6ec4466a393415d65030929330acdf`
- Licence: BlueKitchen BTstack licence, which includes an explicit personal-benefit/non-commercial-use restriction.
- Full licence: [upstream LICENSE](https://github.com/bluekitchen/btstack/blob/9edb5d82ea6ec4466a393415d65030929330acdf/LICENSE).

BTstack's licence permits redistribution under its stated conditions but restricts use to personal benefit and prohibits commercial purpose or monetary gain. Commercial licensing must be arranged with BlueKitchen GmbH: contact@bluekitchen-gmbh.com.

**This is the material licensing limitation for NSSC Player v0.8.0.** The app's own code is MIT-licensed, but a bundled build containing this BTstack version is not an unrestricted permissive open-source distribution. Do not assume the MIT licence grants commercial rights to BTstack.

## Samsung SSC encoder

- Upstream: https://github.com/WillyBilly06/samsung-ssc-encoder
- Licence: BSD 3-Clause, with additional notices for portions adapted from the CELT layer of libopus.
- Full licence and attribution: [android/app/src/main/cpp/ssc/LICENSE.samsung-ssc-encoder.txt](android/app/src/main/cpp/ssc/LICENSE.samsung-ssc-encoder.txt).

## libFLAC

- Version: 1.4.3
- Upstream: https://github.com/xiph/flac
- Licence: BSD-style 3-Clause.
- Copyright and licence notice is retained in the libFLAC source distribution.

## SoXR

- Version: 0.1.3
- Upstream: https://github.com/chirlu/soxr
- Pinned source commit: `945b592b70470e29f917f4de89b4281fbbd540c0`
- Licence: GNU LGPL 2.1 or later.
- The applicable licence is included at [android/app/src/main/assets/third_party/soxr-LICENCE.txt](android/app/src/main/assets/third_party/soxr-LICENCE.txt).

## Android and Kotlin dependencies

AndroidX, Jetpack Compose, Material Components, Kotlin and Gradle dependencies are obtained through their respective package repositories. Their individual licences apply; consult each upstream project and the resolved dependency metadata for the versions used in a build.
