"""Проверка DFU-пакета Adafruit/nRF52 (legacy 0.5).

Использование: python scripts/check_dfu.py CO2-Birdy-2BLE-dfu.zip

Проверяет:
  * структура zip: manifest.json + firmware.bin + firmware.dat
  * manifest: device_type = 82 (nRF52840), legacy dfu_version 0.5, softdevice_req
  * образ: размер > 32 КБ, векторная таблица валидна (SP в RAM, reset-вектор в области приложения)
Код возврата 0 — всё хорошо, 1 — есть проблемы.
"""
import json
import struct
import sys
import zipfile

APP_START = 0x26000          # приложение после бутлоадера + SoftDevice S140 v6
APP_END = 0x47000            # с запасом (адрес сброса должен быть внутри)
RAM_START = 0x20000000
RAM_END = 0x20040000
DEV_TYPE_NRF52840 = 0x52


def main(path: str) -> int:
    errs = []
    try:
        z = zipfile.ZipFile(path)
    except Exception as e:
        print("FAIL: не открыть архив:", e)
        return 1

    names = set(z.namelist())
    for need in ("manifest.json", "firmware.bin", "firmware.dat"):
        if need not in names:
            errs.append("нет файла " + need)
    if errs:
        print("FAIL:", "; ".join(errs))
        return 1

    m = json.loads(z.read("manifest.json"))["manifest"]
    app = m.get("application", {})
    ipd = app.get("init_packet_data", {})

    if m.get("dfu_version") != 0.5:
        errs.append("dfu_version=%r (нужен 0.5 legacy)" % m.get("dfu_version"))
    if ipd.get("device_type") != DEV_TYPE_NRF52840:
        errs.append("device_type=%r (нужен 0x52 nRF52840)" % ipd.get("device_type"))
    if not ipd.get("softdevice_req"):
        errs.append("нет softdevice_req")

    img = z.read("firmware.bin")
    if len(img) < 32 * 1024:
        errs.append("образ слишком мал: %d байт" % len(img))
    if len(img) >= 8:
        sp, reset = struct.unpack("<II", img[:8])
        if not (RAM_START <= sp <= RAM_END):
            errs.append("SP=0x%08X вне RAM" % sp)
        if not (APP_START <= (reset & ~1) < APP_END):
            errs.append("reset-вектор 0x%08X вне области приложения" % reset)
    else:
        errs.append("образ короче 8 байт")

    if errs:
        print("FAIL:", "; ".join(errs))
        return 1
    print("OK: образ %d байт, SP=0x%08X reset=0x%08X, device_type=0x52, dfu 0.5"
          % (len(img), sp, reset))
    return 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: check_dfu.py <package.zip>")
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
