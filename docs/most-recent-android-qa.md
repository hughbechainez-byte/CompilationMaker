# Compilation Maker 0.17.82 Android QA

- Source: c4515ca414f5c415c5f3b6b30748d9011a397a82 (tag v0.17.82; version code 88).
- Local debug build and 206 unit tests passed (138 app, 68 scanner). GitHub signed Android 15 regression passed in non-publishing run 49462423523 and publisher run 49463352559.
- Hidden-excursion fixture SHA-256: 09ad5cee93f38dde907df2d9ecd7189b863499bc079da6c304a3244cd65b4de5. Independent disposable Android test returned the same exact (value, ms) transitions as 0.17.81: (2, 18000), (3, 75000) in FAST and Turbo45. Same exact frame request counts (66 and 144) and one full Turbo fallback; no shadow counters on FAST. No benchmark speed claim.
- Public APK SHA-256: 0a241f73e5b11358fdfc2c28466ada1073d80aaa09d38ae669ee9357287e1a1b. Verified package com.hughbechainez.compilationmaker and unchanged signer SHA-256 4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8.
- No unresolved 0.17.82 release gate failure. Physical-device testing and the full-length matched performance benchmark have not been run. Separate exporter research remains out of scope for this release.
