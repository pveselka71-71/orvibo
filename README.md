# Zásuvky S20 – Android

Aplikace najde v místní Wi-Fi všechny zásuvky Orvibo S20 (UDP broadcast, port 10000),
ukáže jejich stav a umožní je zapínat/vypínat. Názvy (tlačítko ✎ nebo dlouhý stisk na názvu)
se ukládají v telefonu podle MAC adresy.

## Sestavení APK

**GitHub:** workflow `.github/workflows/build.yml` APK sestaví při každém pushi – najdete ho v záložce
*Actions → poslední běh → Artifacts → S20-Zasuvky-apk*.

**Android Studio:** File → Open → tato složka → Build → Build APK(s).

APK je podepsané debug klíčem – v telefonu povolte instalaci z neznámých zdrojů.
