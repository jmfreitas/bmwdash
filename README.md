# bmwdash

A live dashboard for a **BMW E87 118d (N47)** and a **Nissan Qashqai J10 1.5 dCi (K9K)**, running in the browser and talking to the car through an ELM327 OBD-II adapter.

**Open it:** https://jmfreitas.github.io/bmwdash/

## Which car

Pick your car in the selector at the top. Each car is a **profile**: how to address its modules, which modules to scan, and its engine-module DPF identifiers with their scales. Connection, standard OBD gauges, the chart, CSV and the Android app are shared.

- **BMW E87 118d · N47 (2.0 diesel), 2007–2011** — BMW D-CAN addressing (E-series from 03/2007). N47 DPF identifiers with scales estimated from real readings.
- **Nissan Qashqai J10 1.5 dCi · K9K, 2007–2013** — ordinary diagnostic CAN ids (engine 7E0 → 7E8). Renault K9K DPF identifiers with Renault's own scales: soot mass, DPF Δ pressure, temperatures, successful/failed regenerations, distance since the last one, oil dilution, and the engine's *combustion mode*, which says directly when it is regenerating. Many early Euro 4 engines (K9K 282, 106 hp) have no DPF: **Check adapter** tells you whether yours reports one.

Standard OBD gauges work on most cars.

## What it shows

- Speed and RPM gauges, a 60-second trend, and tiles for every sensor the car reports (coolant, boost, rail pressure, fuel rate, consumption…)
- **DPF panel**: regeneration status, the signals behind it, soot and ash mass, back pressure and status changes over time
- Standard OBD fault codes, and a module scan with each module's own fault codes
- **Expert panel**: adapter check, raw console (read-only requests only), identifier sweep
- Trip log with CSV export, and copy buttons on every output box

## What you need

- **An ELM327 adapter that really implements its commands.** BMW module access needs `ATSH`, `ATCAF0`, `ATCRA` and ideally `ATCEA`. Many cheap "v2.1" clones reply OK to these without doing them; ones built on a **PIC18F25K80** chip (v1.5) or a vLinker/OBDLink work. Use **Check adapter** to find out.
- **A browser:** Chrome or Edge (Windows, Mac, Linux), or Chrome 137+ on Android. iPhone isn't supported.

Try **Demo** first to see everything working with simulated data.

### Bluetooth or USB adapters

- Windows, Mac, Linux: pair a classic-Bluetooth adapter in system settings first, then use **Connect Serial / Classic BT**. Bluetooth LE adapters: **Connect Bluetooth LE**.
- Android: same buttons (Chrome 137 or newer).

### Wi-Fi adapters

Browsers can't open the raw TCP connection Wi-Fi adapters use, so a small **bridge** runs on the same device and relays between the page and the adapter. It finds the adapter on the Wi-Fi network by itself, needs no internet, and only accepts connections from that device.

1. Download this repository (Code → Download ZIP) while you still have internet, and unzip it.
2. Plug the adapter in, turn the ignition on, and connect the laptop/phone to the adapter's Wi-Fi network (often called `WiFi_OBDII`, no password). If Windows warns "no internet", stay connected anyway.
3. Start the bridge:
   - **Windows** (nothing to install): double-click `bmwdash-bridge.bat` and keep its window open.
   - **Mac / Linux / Windows with Python:** `python3 bmwdash_bridge.py`
   - **Android:** install [Termux](https://f-droid.org/packages/com.termux/), run `pkg install python` once while online, then `python bmwdash_bridge.py` from the unzipped folder.
4. Open `index.html` from the folder (or `http://localhost:8765/`, which the bridge also serves) and press **Connect Wi-Fi**.

Leave the address box on `auto`, or type the adapter's address if you know it (most use `192.168.0.10:35000`). Both bridges accept `--adapter` / `-Adapter` to fix the address and `--port` / `-Port` to change the local port (default 8765).

### Android app (Wi-Fi adapters)

The easiest way on an Android phone: an app with the dashboard and the Wi-Fi bridge built in. Nothing else to install, and it works without internet.

1. On the phone, open **[Releases → android-latest](https://github.com/jmfreitas/bmwdash/releases/tag/android-latest)**, download `bmwdash.apk` and open it. Allow your browser to install apps when Android asks. New versions install over the old one.
2. In the car: plug the adapter in, turn the ignition on, connect the phone to the adapter's Wi-Fi (answer "keep connection" if Android warns there's no internet).
3. Open **bmwdash** and press **Connect Wi-Fi**.

The app sends adapter traffic over Wi-Fi even when mobile data is on, keeps the screen on, saves trip logs (CSV) to Downloads, and fetches newer dashboard versions from GitHub Pages when the phone has internet. Bluetooth adapters aren't supported in the app; use Chrome for those.

## Notes and safety

- Module requests are limited to read services; anything that writes, codes or resets is blocked. The only write action is **Clear codes** for standard OBD, which asks first.
- The N47 DPF identifiers come from community research; BMW doesn't publish their scaling, so those values are shown raw.
- Don't operate the dashboard while driving.

## Development

The dashboard is a single file, `index.html`, with no build step. The Wi-Fi bridge comes in two equivalent versions: `bmwdash_bridge.py` (Python 3.8+, standard library only) and `bmwdash-bridge.ps1` (built-in Windows PowerShell, started by `bmwdash-bridge.bat`). Pushing to `main` publishes it to GitHub Pages via `.github/workflows/pages.yml`, and builds the Android app via `.github/workflows/android.yml` (published as the `android-latest` release). The app lives in `android/`: a WebView plus `BridgeServer.java`, the same bridge in Java; it packs the repository's `index.html` at build time.

## License

GPL-3.0, see [LICENSE](LICENSE).
