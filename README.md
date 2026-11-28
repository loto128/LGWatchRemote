# LG Watch Remote (Wear OS)

Standalone Wear OS starter app for controlling an LG webOS TV over your local Wi-Fi.

## Important status

This is an Android Studio source project, **not a compiled or tested APK**. The current ChatGPT runtime has no Android SDK/Gradle installation and no ADB connection to your Galaxy Watch Ultra, so it cannot compile or install the app directly. Build it in Android Studio, then install with `adb install`.

The app uses LG webOS SSAP over `wss://TV_IP:3001`, stores the TV pairing key in app-private preferences, and sends Wake-on-LAN magic packets to the configured MAC address. The TV's self-signed TLS certificate is accepted without validation in this prototype; use only on a trusted home LAN. A production release should implement certificate pinning.

## Build

1. Install Android Studio with Android SDK Platform 35 and a JDK 17.
2. Open this folder as a project.
3. Let Gradle sync and build the `app` debug variant.
4. Enable Developer options and ADB debugging on the watch; connect it to ADB over Wi-Fi or USB debugging through a paired phone.
5. Install `app/build/outputs/apk/debug/app-debug.apk`.

## TV setup

On the LG C3:
- Enable **Quick Start+**: Settings → All Settings → General → System → Additional Settings → Quick Start+.
- Enable **Mobile TV On / TV On With Mobile** in the device/network settings if present.
- Pair while the TV is on and approve the on-screen prompt.
- Find the TV IP and MAC in its Network status/details screen or router client list and enter them in the app.

Wake-on-LAN behavior depends on the C3 firmware, standby settings, and network connection. Ethernet is generally more reliable than Wi-Fi for WoL. If the TV does not wake, the magic packet may be blocked by the router or the TV may not keep its network interface awake in standby.

## Current prototype limitations

- Initial remote screen is intentionally simple and uses buttons rather than a polished Wear OS rotary/crown UI.
- Power-on sends five broadcast magic packets, then attempts to reconnect after seven seconds.
- No automatic subnet discovery or TV discovery.
- This prototype has not been tested against the user's specific C3 firmware. SSAP registration manifests and pointer socket behavior can vary by webOS release; validate and adjust against the actual set before relying on it.


## Cloud build with GitHub Actions (no Android Studio required)

1. Create a GitHub repository and upload the contents of this project ZIP (not the ZIP itself).
2. Open the repository's **Actions** tab and enable Actions if prompted.
3. Run **Build LG Watch Remote APK** using **Run workflow**, or push to the `main` branch.
4. Open the completed workflow run, scroll to **Artifacts**, and download `LGWatchRemote-debug-apk`.
5. Extract the downloaded artifact; it contains `app-debug.apk`.

The workflow is included at `.github/workflows/android.yml`. It compiles a debug APK; it does not install it on the watch or validate TV compatibility.
