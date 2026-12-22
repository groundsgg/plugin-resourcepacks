# Changelog

## [1.5.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.4.3...v1.5.0) (2026-12-22)


### Features

* **packs:** enable Java 26.4 HUD, sidebar and dialogue packs ([#55](https://github.com/groundsgg/plugin-resourcepacks/issues/55)) ([57ee175](https://github.com/groundsgg/plugin-resourcepacks/commit/57ee1757d377718e1ec21ca82b2236491cf07bfc))
* **packs:** recognize protocol 779 and format 104 for Minecraft 26.4.1 ([#54](https://github.com/groundsgg/plugin-resourcepacks/issues/54)) ([be8a022](https://github.com/groundsgg/plugin-resourcepacks/commit/be8a022d3dafc306ca6d26356574fa8eaf2532b3))
* **stage:** isolate preview pack sets from global edge ([#53](https://github.com/groundsgg/plugin-resourcepacks/issues/53)) ([2cafe28](https://github.com/groundsgg/plugin-resourcepacks/commit/2cafe28deeed3a22be4082fba5399554ae02753d))


### Bug Fixes

* **resourcepacks:** preserve pending ownership and bound join waits ([12b358f](https://github.com/groundsgg/plugin-resourcepacks/commit/12b358fd7d9167cdb8da126c0e66e6903e5dc96c))

## [1.4.3](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.4.2...v1.4.3) (2026-12-05)


### Bug Fixes

* resolve public plugin dependencies from Maven Central ([#49](https://github.com/groundsgg/plugin-resourcepacks/issues/49)) ([e9e0707](https://github.com/groundsgg/plugin-resourcepacks/commit/e9e0707f3320f799167101379a6326a13d15fd8d))

## [1.4.2](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.4.1...v1.4.2) (2026-12-05)


### Bug Fixes

* forward pack readiness before backend spawn ([#47](https://github.com/groundsgg/plugin-resourcepacks/issues/47)) ([f8875d3](https://github.com/groundsgg/plugin-resourcepacks/commit/f8875d390f68dffa82283fccbe71b041a3b0a1ff))

## [1.4.1](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.4.0...v1.4.1) (2026-11-28)


### Bug Fixes

* personalize resource pack failure feedback ([#45](https://github.com/groundsgg/plugin-resourcepacks/issues/45)) ([aa595ff](https://github.com/groundsgg/plugin-resourcepacks/commit/aa595ffc1af0adb2419c343e5e567c6958c0c264))

## [1.4.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.3.0...v1.4.0) (2026-11-27)


### Features

* gate system badge rendering on the loaded pack ([#43](https://github.com/groundsgg/plugin-resourcepacks/issues/43)) ([5cc47e6](https://github.com/groundsgg/plugin-resourcepacks/commit/5cc47e6ece8d03c2a01e19f9f23f860cfd4d452e))

## [1.3.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.2.0...v1.3.0) (2026-11-20)


### Features

* **resourcepacks:** confirm pinned dialogue assets to backends ([#42](https://github.com/groundsgg/plugin-resourcepacks/issues/42)) ([2034f1d](https://github.com/groundsgg/plugin-resourcepacks/commit/2034f1dcf1a6291cc5fad20cec52b96a92ddc9b6))
* verify loaded HUD font packs per player session ([#39](https://github.com/groundsgg/plugin-resourcepacks/issues/39)) ([28f616f](https://github.com/groundsgg/plugin-resourcepacks/commit/28f616fa59f6102c7dd9ffa100ffc296739ecfd4))


### Bug Fixes

* **resourcepacks:** complete sessions when style delivery fails ([#41](https://github.com/groundsgg/plugin-resourcepacks/issues/41)) ([4606ff3](https://github.com/groundsgg/plugin-resourcepacks/commit/4606ff3ca646e8efdcfa64ff6003a9db23d295e3))

## [1.2.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.1.2...v1.2.0) (2026-10-30)


### Features

* **sidebar:** bridge verified font readiness to lobby ([#37](https://github.com/groundsgg/plugin-resourcepacks/issues/37)) ([aef824f](https://github.com/groundsgg/plugin-resourcepacks/commit/aef824f918e60cc367531a6e5012aa4ad813cc54))

## [1.1.2](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.1.1...v1.1.2) (2026-10-17)


### Bug Fixes

* **chat:** align context and message-level colors ([#35](https://github.com/groundsgg/plugin-resourcepacks/issues/35)) ([d2bb107](https://github.com/groundsgg/plugin-resourcepacks/commit/d2bb1075934b377370b390cbe2519ba7a03d588f))

## [1.1.1](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.1.0...v1.1.1) (2026-10-17)


### Bug Fixes

* **chat:** consume the shared system layout with updated locks ([#33](https://github.com/groundsgg/plugin-resourcepacks/issues/33)) ([a05c753](https://github.com/groundsgg/plugin-resourcepacks/commit/a05c753bacff8ee4166b02564962e998d6ff9508))

## [1.1.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v1.0.0...v1.1.0) (2026-10-14)


### Features

* **chat:** unify localized resourcepacks messages ([#31](https://github.com/groundsgg/plugin-resourcepacks/issues/31)) ([90959a3](https://github.com/groundsgg/plugin-resourcepacks/commit/90959a3808563bba116ce7110a47acaa4f090ab4))

## [1.0.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.2.0...v1.0.0) (2026-10-06)


### ⚠ BREAKING CHANGES

* the proxy rejects 26.2 / format 88 pack-set manifests.

### Features

* read the 26.3 pack set ([#29](https://github.com/groundsgg/plugin-resourcepacks/issues/29)) ([b5f0875](https://github.com/groundsgg/plugin-resourcepacks/commit/b5f08758293336270fcdeb83bed7c0ff34b447c9))

## [0.2.0](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.11...v0.2.0) (2026-09-15)


### Features

* **velocity:** consume immutable release pins ([#27](https://github.com/groundsgg/plugin-resourcepacks/issues/27)) ([f1e4541](https://github.com/groundsgg/plugin-resourcepacks/commit/f1e454191ba615b7c601b91ab518dab204bf4366))

## [0.1.11](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.10...v0.1.11) (2026-09-15)


### Bug Fixes

* apply changed resource packs at server transitions ([#25](https://github.com/groundsgg/plugin-resourcepacks/issues/25)) ([423bde6](https://github.com/groundsgg/plugin-resourcepacks/commit/423bde6f16ec48e3d74609cb50c8295b9cab7e14))

## [0.1.10](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.9...v0.1.10) (2026-09-06)


### Bug Fixes

* await resource pack response during configuration ([#23](https://github.com/groundsgg/plugin-resourcepacks/issues/23)) ([15d3cb2](https://github.com/groundsgg/plugin-resourcepacks/commit/15d3cb2b081fcd850339f01fb2ac88a626db7daf))

## [0.1.9](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.8...v0.1.9) (2026-09-06)


### Bug Fixes

* preserve resource pack join prompt ([#22](https://github.com/groundsgg/plugin-resourcepacks/issues/22)) ([c37c720](https://github.com/groundsgg/plugin-resourcepacks/commit/c37c720677197d8ad89d877140b1fbe94dc7bc27))
* update plugin metadata ([#20](https://github.com/groundsgg/plugin-resourcepacks/issues/20)) ([2e63882](https://github.com/groundsgg/plugin-resourcepacks/commit/2e638823ac5967e12c0f12e6999d3d901df35da7))

## [0.1.8](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.7...v0.1.8) (2026-08-22)


### Bug Fixes

* send resourcepacks after server connect ([#18](https://github.com/groundsgg/plugin-resourcepacks/issues/18)) ([0036eb5](https://github.com/groundsgg/plugin-resourcepacks/commit/0036eb573ed4779bed221f411b023cbea60964cc))

## [0.1.7](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.6...v0.1.7) (2026-08-22)


### Bug Fixes

* attribute resource packs before sending ([#16](https://github.com/groundsgg/plugin-resourcepacks/issues/16)) ([59f47a3](https://github.com/groundsgg/plugin-resourcepacks/commit/59f47a3212e51e67917ff6444193d8295c07ecee))

## [0.1.6](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.5...v0.1.6) (2026-08-22)


### Bug Fixes

* deserialize resourcepack settings without Kotlin metadata ([#14](https://github.com/groundsgg/plugin-resourcepacks/issues/14)) ([2cbd23d](https://github.com/groundsgg/plugin-resourcepacks/commit/2cbd23d4fdd0bbdeb2a60949eee5f49b2d14e081))

## [0.1.5](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.4...v0.1.5) (2026-08-22)


### Bug Fixes

* log effective resourcepack channel ([#12](https://github.com/groundsgg/plugin-resourcepacks/issues/12)) ([9ab8300](https://github.com/groundsgg/plugin-resourcepacks/commit/9ab8300cc3d22c6890066cefb7353b2df1ac4f50))

## [0.1.4](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.3...v0.1.4) (2026-08-21)


### Bug Fixes

* create resourcepack plugin data directory ([#10](https://github.com/groundsgg/plugin-resourcepacks/issues/10)) ([027b71a](https://github.com/groundsgg/plugin-resourcepacks/commit/027b71a2dd2470b9a0baa489e72a0bf5143e2072))

## [0.1.3](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.2...v0.1.3) (2026-08-21)


### Bug Fixes

* report resourcepack cache sync failures ([#8](https://github.com/groundsgg/plugin-resourcepacks/issues/8)) ([4740859](https://github.com/groundsgg/plugin-resourcepacks/commit/47408598b45184041ea6ff4e48d694c33c822c57))

## [0.1.2](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.1...v0.1.2) (2026-08-20)


### Bug Fixes

* **release:** grant SBOM asset permission ([eecf86f](https://github.com/groundsgg/plugin-resourcepacks/commit/eecf86f5c17f10ed1eb6634e0589cf185095b693))
* **release:** grant SBOM asset permission ([365f86a](https://github.com/groundsgg/plugin-resourcepacks/commit/365f86a7b4bdc2ff41791f454110029950b1e679))

## [0.1.1](https://github.com/groundsgg/plugin-resourcepacks/compare/v0.1.0...v0.1.1) (2026-08-20)


### Bug Fixes

* **release:** constrain package credential forwarding ([4d9d155](https://github.com/groundsgg/plugin-resourcepacks/commit/4d9d155342f9216a9c63ca75602eb97c8b51c075))
* **release:** constrain package credential forwarding ([45d5e46](https://github.com/groundsgg/plugin-resourcepacks/commit/45d5e46584b4d5d43efa6c7771c0cb2cf8c5e440))

## 0.1.0 (2026-08-20)


### Features

* add cached resourcepack delivery plugin ([2b96e15](https://github.com/groundsgg/plugin-resourcepacks/commit/2b96e155e688f2fa11db590e570a4be72ced15e5))
* bootstrap resourcepack channel from environment ([7ab892b](https://github.com/groundsgg/plugin-resourcepacks/commit/7ab892be4128d49cde7f870133b76fedcdde078b))
* deliver cached packsets on velocity ([9212f22](https://github.com/groundsgg/plugin-resourcepacks/commit/9212f223137eeefc489a97ce36232e873e5b2081))
* scaffold resourcepacks plugin ([4ffc80d](https://github.com/groundsgg/plugin-resourcepacks/commit/4ffc80d16834d7c68ae52dac73c0947fb5bc8108))


### Bug Fixes

* close velocity config and status races ([a177b0e](https://github.com/groundsgg/plugin-resourcepacks/commit/a177b0e84e7b221bd4d5900bd499f6aead8fb4cb))
* close velocity config subscription gap ([58dd1f3](https://github.com/groundsgg/plugin-resourcepacks/commit/58dd1f3f7fc6e905763b3baecdc29cc749b64f83))
* harden velocity pack delivery ([efff06c](https://github.com/groundsgg/plugin-resourcepacks/commit/efff06c46662795a312fa2a03e1cf8683721224f))
* propagate resourcepacks release versions ([594401f](https://github.com/groundsgg/plugin-resourcepacks/commit/594401fe59c95d05b21ef196cf94e6f6ea46c5bc))
* publish resourcepacks plugin OCI image ([4aaf888](https://github.com/groundsgg/plugin-resourcepacks/commit/4aaf8885fc319b0bafbfa172a4a3e3ed87379786))
* support environment credentials for plugin resolution ([6994410](https://github.com/groundsgg/plugin-resourcepacks/commit/699441028be93adc5e91fe9ee466363c1e097e43))
* validate settings and status ownership ([4b46c47](https://github.com/groundsgg/plugin-resourcepacks/commit/4b46c472923e5184fcbc102aa03df8a7af02037a))
* verify resourcepacks shadow metadata ([b32da39](https://github.com/groundsgg/plugin-resourcepacks/commit/b32da3943ab129b845dee2de9f340b33e897d101))
