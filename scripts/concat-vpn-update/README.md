# Local Concat update and relay tooling

This directory preserves the Python APK delta generators, verified update publisher,
0.2.44-to-0.2.45 optimized-patch publication example, and a v0.2.42 relay source snapshot.
No release APKs, signing keys, access tokens, or live server configuration are included.

The publisher's default paths are for a local development deployment; adapt ROOT, WEB,
and TOOLS to your installation before use. Python 3, Android SDK build tools, and
the external binary-delta tools required by apk_delta_v2.py must be available.
Run the publisher only on a trusted deployment host. It verifies live manifest
hashes before pruning obsolete patches. The relay snapshot is not a deployment of
a running service; provision its authentication and network settings separately.

The Android source published in this fork has intentionally neutral server defaults:
DeltaDownload.kt uses a reserved invalid example update URL, the network-security
configuration does not permit cleartext traffic by default, and McpSettings.kt
does not prefill a private relay URL. Configure your own trusted HTTPS update
server and authenticated relay before using these features. Local deployment
copies may retain a private configuration outside the public Git snapshot.
