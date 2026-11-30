# Phase 0: Creator 5 LAN Protocol & G-Code Discovery

Quick, zero-dependency Python 3 tools to verify the FlashForge Creator 5 LAN-only API and extract authentic multi-toolhead G-code profiles before building the Android app.

## 1. Discover & Probe Printer on LAN

```bash
# 1. Try automatic UDP discovery on local LAN
python3 tools/phase0/ff_lan_probe.py discover

# 2. Check open ports (8898/8899/8080) and read M115/M105/M119/M27
python3 tools/phase0/ff_lan_probe.py info --ip <PRINTER_IP>

# 3. Query full HTTP :8898/detail status (auto-detects serialNumber via M115)
python3 tools/phase0/ff_lan_probe.py detail --ip <PRINTER_IP> --code <CHECK_CODE>

# 4. Test uploading a pre-sliced .gcode file (upload-only, safe dry test)
python3 tools/phase0/ff_lan_probe.py upload --ip <PRINTER_IP> --code <CHECK_CODE> --file sample.gcode
```

## 2. Analyze a Flash Studio Desktop Creator 5 `.gcode`

Export a small 2-color test print from **Flash Studio Desktop** for the Creator 5, then run:

```bash
python3 tools/phase0/gcode_analyzer.py /path/to/sample.gcode --out tools/phase0/creator5_profile_report.json
```

This extracts the exact thumbnail headers, Start/End G-code, and `T0`–`T3` toolchange sequences needed to author `creator5.def.json` for CuraEngine in Phase 2.

