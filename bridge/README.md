# Redmi ADB

Personal Android 10 build. Requires an authorized USB connection, a dedicated PC, Magisk and Android ADB authentication. Review the private LAN address constants in Transport.kt, MediaLink.kt and desktop/wifi_link.py for your deployment. Do not expose the ports on a router.

1. Use desktop/wifi_link.py enroll on the trusted USB connection. Keep the PC private key local. Use pin for the media certificate.
2. Build the companion with gradlew :bridge:assembleRelease -PbridgeClientCert=<absolute path to the public client.der>. The personal build uses the local Android debug signing identity. Keep the same signing key for updates. Never commit keys or APK files.
3. Install the companion and enable it using its visible control. Grant root only to the verified package for its fixed guard. Use desktop/wifi_link.py pin-bridge over USB. Existing pins are never overwritten.
4. Disconnect USB and run desktop/wifi_link.py probe, then desktop/Start-LindaWifi.ps1 -Install. The service uses mutual TLS on 37564. Its guarded ADB port 37565 is blocked from the LAN. The PC exposes the paired tunnel only on 127.0.0.1:37562.
5. Disable the service from the notification before removing it. The PC stop marker alone does not disable the Android listener. Check MIUI startup and battery restrictions after reboot.

The camera and microphone still require Linda and their own TLS connection on 37563. Stopping or updating Linda does not stop the separate ADB service. Android can stop the service and a Wi-Fi interruption may delay reconnects.
