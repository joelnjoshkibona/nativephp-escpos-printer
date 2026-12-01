# Blutrixx ESC/POS Printer

A [NativePHP Mobile](https://nativephp.com) plugin for talking to Bluetooth ESC/POS thermal receipt printers — connect, print formatted text with an optional logo, and get notified of connection/print state via native events.

Composer package: `blutrixx/nativephp-escpos-printer`
Repo: `joelnjoshkibona/nativephp-escpos-printer`
Current release: `v2.1.0` (see [Upgrading from 1.x](#upgrading-from-1x))

## Requirements

- PHP ^8.2 and `nativephp/mobile` ^4.0
- Android: pulls in `com.github.DantSu:ESCPOS-ThermalPrinter-Android:3.3.0` via JitPack (repository auto-registered by this plugin's manifest) and declares the Bluetooth permissions (see [Android manifest](#android-manifest) below).
- iOS: declares `NSBluetoothAlwaysUsageDescription` / `NSBluetoothPeripheralUsageDescription` and the `bluetooth-central` background mode.

## Installation

```bash
composer require blutrixx/nativephp-escpos-printer:^2.0
```

Laravel auto-discovers `EscPosPrinterServiceProvider`. List it in your app's `NativeServiceProvider::plugins()` so it is compiled into the native build.

## Calling it from a web view

Every function is also a bridge function, so a Vue/React interface inside the app can call it directly with NativePHP's bridge (`POST /_native/api/call` with `{ method, params }`), no PHP route needed:

| Function | Params | Answer |
|---|---|---|
| `EscPosPrinter.Status` | | `{ bluetooth: on\|off\|none, granted, scan, connected, device }` |
| `EscPosPrinter.CheckPermissions` | | `{ granted, scan }`: may use paired printers / may search for new ones |
| `EscPosPrinter.RequestPermissions` | | `{ granted, asked }`: asks Android for what is missing (Android 12+: one "nearby devices" question); read the answer later with Status |
| `EscPosPrinter.EnableBluetooth` | | `{ enabled: true }`, or `{ enabled: false, asked: true }` while Android's "turn on Bluetooth?" question shows |
| `EscPosPrinter.Scan` | | `{ started }`: a 20-second search (Android's discovery, as its own Bluetooth screen uses: classic devices and low-energy ones that say a name); the paired devices are listed at once |
| `EscPosPrinter.Found` | | `{ scanning, devices: [{ name, address, bond: none\|bonding\|bonded\|failed, likely, kind: classic\|le\|dual\|unknown }] }`: the devices that say a name, as Android's own list (param `unnamed: true` keeps the others); likely printers sorted first. A name a device says only later is picked up (2.1) |
| `EscPosPrinter.StopScan` | | `{ stopped }` |
| `EscPosPrinter.Pair` | `address` | `{ bond: bonding\|bonded }`; Android asks the PIN when the device has one. Poll BondState until `bonded` (or `failed`) |
| `EscPosPrinter.BondState` | `address` | `{ bond: none\|bonding\|bonded\|failed }`: `failed` when the last pairing was refused or timed out (2.1) |
| `EscPosPrinter.GetPrinters` | | `{ printers: [{ name, address }] }`: the paired devices only |
| `EscPosPrinter.Connect` | `address?` | `{ device, address }`; an address is tried even when not paired (printers built into some terminals never finish pairing, 2.1); without one, the first paired device that answers |
| `EscPosPrinter.IsConnected` | | `{ connected, device }` |
| `EscPosPrinter.Print` | `commands` | `{ printed }` |
| `EscPosPrinter.TestPrint` | `title?` | `{ printed }` |
| `EscPosPrinter.ConvertLogo` | `image` (base64) or `filename` | `{ hex }`, to put between `<img>` and `</img>` |
| `EscPosPrinter.Disconnect` | | `{ disconnected }` |

## Errors

A failed call answers `{ error: <code> }`, always one of these short codes (never a sentence, never data from the print), so an app can translate them:

| Code | Meaning |
|---|---|
| `permission` | The Bluetooth permission is not granted (call RequestPermissions) |
| `no-bluetooth` | The phone has no Bluetooth |
| `bluetooth-off` | Bluetooth is switched off |
| `no-printer` | No paired device answered (or none has the given address) |
| `not-connected` | Print, TestPrint or ConvertLogo without a connected printer |
| `print-failed` | The printer did not take the print |
| `nothing-to-print` | Print without `commands` |
| `no-logo` | ConvertLogo could not read the image |
| `scan-failed` | Android would not start a search |
| `pair-failed` | Pairing could not start (or a bad address) |
| `not-in-app` | (PHP facade only) not running inside the native app |

## How the bridge works

Unlike `blutrixx/nativephp-device-utils`, every method on this package's facade is **synchronous** — connect, print, and status checks all block and return a real result, no `native-event` listening required. Internally each call goes through `nativephp_call()` with JSON-encoded params and a JSON-decoded response.

```php
use Blutrixx\EscPosPrinter\Facades\EscPosPrinter;

if (! EscPosPrinter::isConnected()) {
    EscPosPrinter::connect();
}

EscPosPrinter::print("Hello, receipt!\n");
```

Three native events still exist for cases where you want to react to connection state changing *outside* a direct method call (e.g. the printer disconnecting mid-session) — listen for these the same way described in `blutrixx/nativephp-device-utils`' README if you need them.

## Logo printing: you supply your own logo

`print()` and `testPrint()` support a `{{LOGO}}` or `{{LOGO:filename.png}}` placeholder inside the ESC/POS command string, which gets swapped for the actual printed bitmap. **This package ships no default logo asset** — that's deliberate. It used to (an earlier, single-app version of this plugin hardcoded one brand's logo as the default), but a shared plugin can't sensibly default to any one app's branding, so:

1. Publish the config: `php artisan vendor:publish --tag=escpos-printer-config`
2. Bundle your own logo image into your app's own native build assets (this package doesn't manage that for you — it only resolves a *filename* at print time; getting that file onto the device is your app's asset pipeline).
3. Point `config/escpos-printer.php`'s `default_logo` (or the `ESCPOS_PRINTER_DEFAULT_LOGO` env var) at that filename, **or** always pass it explicitly:

```php
EscPosPrinter::processLogoInCommands("[C]<img>{{LOGO:my-brand-logo.png}}</img>\n");
// or, with ESCPOS_PRINTER_DEFAULT_LOGO=my-brand-logo.png set:
EscPosPrinter::processLogoInCommands("[C]<img>{{LOGO}}</img>\n");
```

From a web view it is usually simpler to keep the logo in the interface's own code and pass the image itself: `EscPosPrinter.ConvertLogo` with `{ image: '<base64 PNG>' }` (PHP: `EscPosPrinter::convertLogoImage($base64)`), so nothing has to be bundled into the Android assets.

If neither an explicit filename nor a configured default is available, the `{{LOGO}}` line is silently dropped from the print job — the receipt still prints, just without a logo, rather than falling back to any particular app's image.

## API reference

| Method | Returns | Notes |
|---|---|---|
| `checkPermissions()` | `array` | Bluetooth permission status |
| `requestPermissions()` | `array` | Asks Android for BLUETOOTH_CONNECT (Android 12+); `{granted, asked}` |
| `connect(?string $address)` | `array` | Connects to the paired printer with that address, else the first bonded printer that answers |
| `disconnect()` | `array` | |
| `isConnected()` | `bool` | |
| `getPrinters()` | `array` | List of bonded Bluetooth devices |
| `ensureConnected()` | `array` | Connects only if not already connected — safe to call before every print |
| `print(string $commands)` | `array` | Connects first if needed, resolves any `{{LOGO}}` placeholder, strips empty `<img></img>` tags, then prints |
| `testPrint(?string $title)` | `array` | Prints a test receipt |
| `processLogoInCommands(string $commands)` | `string` | Resolves a `{{LOGO}}`/`{{LOGO:file.png}}` placeholder to hex; called automatically by `print()` |
| `convertLogo(string $filename)` | `array` | Converts an image (from your app's bundled assets) to an ESC/POS hex string — `{hex: string}` on success |
| `convertLogoImage(string $base64)` | `array` | The same from the image itself (base64 PNG/JPEG) |

```php
use Blutrixx\EscPosPrinter\Facades\EscPosPrinter;

EscPosPrinter::ensureConnected();
EscPosPrinter::print("[C]<b>RECEIPT</b>\n[L]Item 1          $5.00\n");
EscPosPrinter::testPrint();
EscPosPrinter::disconnect();
```

## Events

All under `Blutrixx\EscPosPrinter\Events\*`: `PrinterConnected`, `PrinterDisconnected`, `PrintCompleted`, `PrintFailed`.

## Android manifest

```
BLUETOOTH, BLUETOOTH_ADMIN          maxSdkVersion 30 (Android 11 and older; granted at install)
BLUETOOTH_CONNECT                   Android 12+: use paired printers
BLUETOOTH_SCAN (neverForLocation)   Android 12+: search for printers, without location
ACCESS_FINE_LOCATION                maxSdkVersion 30: Android 11 and older need it to search
```
On Android 12 and later the person sees one "nearby devices" question and never a location one. The Bluetooth hardware feature is declared `required: false`, so the app still installs on devices without Bluetooth; Status then says `bluetooth: none`.

## Setting a printer up in the app

A typical flow, all from the web view: `Status` → (`RequestPermissions` when `granted`/`scan` is false) → (`EnableBluetooth` when `bluetooth` is `off`) → `Scan`, then poll `Found` every second or so → the person taps a printer → `Pair` when its `bond` is `none`, poll `Found` until it is `bonded` → `Connect { address }` → `TestPrint`. Remember the address and pass it to `Connect` next time.

## Quick start

```php
// routes/api.php
Route::post('/printer/print-receipt', function () {
    return \Blutrixx\EscPosPrinter\Facades\EscPosPrinter::print(
        "[C]<img>{{LOGO}}</img>\n" .
        "[C]<b>Thank you for your purchase</b>\n" .
        "[L]Total: $42.00\n"
    );
});
```

## Upgrading from 1.x

- **Errors are codes now.** 1.x answered `{ error: "Bluetooth is not enabled" }` and similar sentences; 2.0 answers the codes in [Errors](#errors). Code that only checked `isset($r['error'])` keeps working; code that showed or matched the sentence must map the codes.
- **RequestPermissions really asks.** 1.x only reported whether the permission was granted; 2.0 shows Android's permission question (Android 12+) and answers `{ granted: false, asked: true }` while it is open.
- **Connect can take an address**, and answers `{ device, address }`; IsConnected names the device.
- **Setting up in the app**: Status, EnableBluetooth, Scan, Found, StopScan and Pair are new, so a printer can be found and paired without leaving the app. The manifest adds BLUETOOTH_SCAN (neverForLocation) and, for Android 11 and older only, ACCESS_FINE_LOCATION.
- **ConvertLogo can take the image itself** (`image`, base64) as well as a `filename`.
- Needs `nativephp/mobile` ^4.0 (1.1 also allowed ^3.3).
