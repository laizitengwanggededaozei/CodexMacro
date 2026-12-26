"""Disposable API35 emulator + real Android BLE host stack; no fake app callbacks."""
import asyncio
import json
import pathlib
import re
import subprocess
import xml.etree.ElementTree as ET

from bumble.core import AdvertisingData, UUID
from bumble.att import ATT_Error
from bumble.device import Device, DeviceConfiguration
from bumble.hci import Address
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport

PKG = "com.patchself.codexmacro"
REPORT_MAP = bytes.fromhex(
    "05010906a1018501050719e029e7150025017501950881029501750881019506750815002565050719002965810005081901290515002501750195059102750395019103c0"
    "0600ff0901a1018506150026ff007508953f09018102953f09029102c0"
    "05010906a1018502051019002affff150026ffff751095018140c0"
)

def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=20).strip()

def ui():
    adb("shell", "uiautomator", "dump", "/sdcard/hogp-screen.xml")
    return ET.fromstring(adb("shell", "cat", "/sdcard/hogp-screen.xml"))

def click_label(root, target, allowed):
    matches = [
        n for n in root.iter("node")
        if n.get("package", "") in allowed and
        (n.get("text", "") == target or n.get("content-desc", "") == target) and
        n.get("enabled") == "true"
    ]
    if len(matches) != 1:
        return False
    coords = list(map(int, re.findall(r"\d+", matches[0].get("bounds", ""))))
    assert len(coords) == 4 and coords[2] > coords[0] and coords[3] > coords[1]
    adb("shell", "input", "tap", str((coords[0]+coords[2])//2), str((coords[1]+coords[3])//2))
    return True

async def start_controller():
    for _ in range(12):
        tree = await asyncio.to_thread(ui)
        if any(n.get("package")=="android" and n.get("text")=="Pixel Launcher isn\x27t responding" for n in tree.iter("node")):
            if await asyncio.to_thread(click_label,tree,"Close app",{"android"}):
                print("STAGE closed observed Pixel Launcher ANR on disposable emulator")
                await asyncio.to_thread(adb,"shell","am","start","-W","-n",PKG+"/.MainActivity")
                await asyncio.sleep(1)
                continue
        if await asyncio.to_thread(click_label, tree, "Start", {PKG}):
            print("STAGE app Start actual UI tap")
            return
        await asyncio.sleep(1)
    raise AssertionError("No unique enabled Start button in actual app UI")

async def confirm_pairing(expected_address):
    while True:
        try:
            tree = await asyncio.to_thread(ui)
            labels=" ".join((n.get("text","")+" "+n.get("content-desc","")) for n in tree.iter("node"))
            is_expected = "CodexMacro diagnostic host" in labels or expected_address.lower() in labels.lower()
            if is_expected and await asyncio.to_thread(click_label, tree, "Pair", {"com.android.settings", "com.google.android.settings", "com.android.systemui"}):
                print("STAGE confirmed actual Android system Pair dialog")
        except (subprocess.SubprocessError, ET.ParseError):
            pass
        await asyncio.sleep(1)

def only(items, label):
    assert len(items) == 1, (label, len(items))
    return items[0]

def adapter_name():
    data=adb("shell","dumpsys","bluetooth_manager")
    matches=re.findall(r"(?m)^  name: (.+)$",data)
    assert len(matches)==1,("expected one actual local adapter name",matches)
    return matches[0].strip()

async def expect_adapter_name(expected):
    observed=[]
    for _ in range(10):
        observed.append(await asyncio.to_thread(adapter_name))
        if len(observed)>=2 and observed[-2:]==[expected,expected]:
            print("STAGE actual adapter name stable:",expected,"samples",observed)
            return
        await asyncio.sleep(0.5)
    raise AssertionError(("adapter name did not stabilize",expected,observed))

async def main():
    assert adb("get-serialno") == "emulator-5558"
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1"
    original=await asyncio.to_thread(adapter_name)
    print("STAGE actual adapter name before app Start:",original)
    assert original and original!="Codex Micro","Fresh AVD must have non-Codex default Bluetooth adapter name"
    await start_controller()
    async with await open_transport("android-netsim:name=codexmacro-test-host") as transport:
        device = Device.from_config_with_hci(
            DeviceConfiguration(name="CodexMacro diagnostic host", address=Address.generate_static_address()),
            transport.source, transport.sink,
        )
        device.pairing_config_factory = lambda connection: PairingConfig(
            sc=True, mitm=False, bonding=True, delegate=PairingDelegate()
        )
        await device.power_on()
        print("STAGE Bumble host controller connected to Android netsim")
        seen = {}
        found = asyncio.Event()
        def on_adv(adv):
            entry = seen.setdefault(adv.address, {"hid":False, "name":None, "connectable":False})
            for t in (AdvertisingData.Type.COMPLETE_LIST_OF_16_BIT_SERVICE_CLASS_UUIDS,
                      AdvertisingData.Type.INCOMPLETE_LIST_OF_16_BIT_SERVICE_CLASS_UUIDS):
                entry["hid"] |= UUID(0x1812) in (adv.data.get(t) or [])
            entry["name"] = adv.data.get(AdvertisingData.Type.COMPLETE_LOCAL_NAME) or entry["name"]
            entry["connectable"] |= adv.is_connectable
            if entry["hid"] and entry["name"] and entry["connectable"]:
                found.set()
        device.on("advertisement", on_adv)
        await device.start_scanning(legacy=False, active=True)
        try:
            await asyncio.wait_for(found.wait(),30)
        finally:
            print("STAGE actual scan HID/name/connectable matches:", [{"name":e["name"],"hid":e["hid"],"connectable":e["connectable"]} for e in seen.values() if e["hid"]])
            await device.stop_scanning(legacy=False)
        candidates=[(a,e) for a,e in seen.items() if e["hid"] and e["name"] and e["connectable"]]
        addr, record = only(candidates, "connectable 1812 advertisement with name")
        print("STAGE advertising HOGP 1812, name=", record["name"])
        assert record["name"] == original, "Compatibility APK must advertise original short phone name"
        await expect_adapter_name(original)
        conn = await asyncio.wait_for(device.connect(addr),30)
        print("STAGE real LE connection established")
        client=conn.gatt_client
        await client.request_mtu(247)
        await client.discover_services()
        print("STAGE discovered services", [str(s.uuid) for s in client.services])
        hid=only(client.get_services_by_uuid(UUID(0x1812)),"HID service")
        dis=only(client.get_services_by_uuid(UUID(0x180A)),"Device Information")
        await hid.discover_characteristics()
        await dis.discover_characteristics()
        pnp=await only(dis.get_characteristics_by_uuid(UUID(0x2A50)),"PnP").read_value()
        print("STAGE actual read PnP",pnp.hex())
        assert pnp == bytes.fromhex("023a3060830501")
        report_map=await only(hid.get_characteristics_by_uuid(UUID(0x2A4B)),"Report Map").read_value()
        print("STAGE actual read report map",report_map.hex())
        assert report_map == REPORT_MAP
        # All report-reference descriptors are encrypted on this product,
        # so before pairing identify only the exact pinned schema's appended
        # fifth report; re-check its real Report Reference after encryption.
        reports=hid.get_characteristics_by_uuid(UUID(0x2A4D))
        assert len(reports)==5 and [c.handle for c in reports]==sorted(c.handle for c in reports)
        led=reports[-1]
        await led.discover_descriptors()
        assert all(d.type!=UUID(0x2902) for d in led.descriptors), "Keyboard output has unexpected CCCD"
        assert int(led.properties)&0x0e==0x0e, "LED characteristic lacks read/write/write-no-response"
        assert not conn.is_encrypted
        try:
            await led.write_value(b"\x01",with_response=True)
        except ATT_Error as exc:
            assert exc.error_code in (0x05,0x08,0x0f,0x06),repr(exc)
            print("STAGE unencrypted/unbonded LED write rejected actual ATT",exc.error_code)
        else:
            raise AssertionError("Unencrypted/unbonded report write unexpectedly accepted")
        await asyncio.to_thread(adb,"shell","am","start","-W","-a","android.settings.BLUETOOTH_SETTINGS")
        print("STAGE opened real Android Bluetooth settings for pairing consent")
        pair_ui_task=asyncio.create_task(confirm_pairing(str(device.random_address).split("/")[0]))
        encrypted=asyncio.Event()
        def encryption_changed():
            if conn.is_encrypted: encrypted.set()
        conn.on(conn.EVENT_CONNECTION_ENCRYPTION_CHANGE,encryption_changed)
        pairing=asyncio.create_task(conn.pair())
        try:
            await asyncio.wait_for(encrypted.wait(),45)
            # Earliest real encrypted event; record actual Android bond phase
            # from product logs, not the host's local pair task completion.
            print("STAGE encryption-change observed, pairing task done=",pairing.done())
            await led.write_value(b"\x01",with_response=True)
            print("STAGE earliest encrypted keyboard LED write accepted")
            await asyncio.wait_for(pairing,45)
        finally:
            pair_ui_task.cancel()
            await asyncio.gather(pair_ui_task,return_exceptions=True)
            if not pairing.done():
                pairing.cancel()
                await asyncio.gather(pairing,return_exceptions=True)
        assert conn.is_encrypted, "BLE pair did not establish encryption"
        print("STAGE pairing completed (encrypted link)")
        refs={}
        for c in hid.get_characteristics_by_uuid(UUID(0x2A4D)):
            await c.discover_descriptors()
            rr=only([d for d in c.descriptors if d.type == UUID(0x2908)],"report reference")
            ref=await rr.read_value()
            refs[ref]=c
        assert set(refs)=={b"\x01\x01",b"\x01\x02",b"\x02\x01",b"\x06\x01",b"\x06\x02"},[r.hex() for r in refs]
        print("STAGE report references", [r.hex() for r in refs])
        assert refs[b"\x01\x02"].handle==led.handle, "Pinned fifth output handle did not match actual 0102 reference"

        await asyncio.to_thread(adb,"shell","am","start","-W","-n",PKG+"/.MainActivity")
        await led.write_value(b"\x01",with_response=True)
        assert await led.read_value()==b"\x00","Preadmission LED read must be placeholder"
        prelogs=adb("logcat","-d","-s","CodexMicroService:I","*:S")
        assert "HID host admitted subscriptions=" not in prelogs,"LED-only incorrectly admitted unclaimed host"
        early=[line for line in prelogs.splitlines() if "HID keyboard LED write bond=" in line]
        assert early, "No actual accepted pre-admission LED metadata"
        print("STAGE actual pre-admission LED traces",early)
        print("STAGE actual early encrypted BOND_BONDING reproduced=",any("bond=11 admitted=false" in line for line in early))
        print("STAGE valid encrypted LED 0x01 cached before admission; read placeholder zero; no admission")
        vendor_reply=asyncio.Queue()
        for ref in (b"\x01\x01",b"\x02\x01",b"\x06\x01"):
            c=refs[ref]
            await c.subscribe(vendor_reply.put_nowait if ref==b"\x06\x01" else lambda data:None)
            cccd=only([d for d in c.descriptors if d.type==UUID(0x2902)],"CCCD")
            assert await cccd.read_value()==b"\x01\x00",ref.hex()
            print("STAGE real encrypted CCCD committed",ref.hex())
        rpc=b'{"method":"sys.version","id":731}\n'
        frame=bytes([2,len(rpc)])+rpc+bytes(61-len(rpc))
        await refs[b"\x06\x02"].write_value(frame,with_response=True)
        payload=bytearray()
        while b"\n" not in payload:
            report=await asyncio.wait_for(vendor_reply.get(),10)
            assert len(report)==63 and report[0]==2
            payload+=report[2:2+report[1]]
        answer=json.loads(payload.decode())
        assert answer["id"]==731 and answer.get("result"), answer
        print("STAGE actual app vendor RPC response received",answer)
        logs=adb("logcat","-d","-s","CodexMicroService:I","*:S")
        assert re.search(r"HID host admitted subscriptions=.* bonded=true",logs),"Actual Android admitted peer not confirmed bonded"
        assert "first supported JSON RPC" in logs
        print("STAGE Android production admission + RPC trace confirmed")
        assert await led.read_value()==b"\x01","Admitted peer did not apply its pre-admission LED"
        for value in (b"\x00",b"\x1f",b"\x01"):
            await led.write_value(value,with_response=True)
            assert await led.read_value()==value,"Active LED output readback mismatch"
            print("STAGE active valid encrypted LED actual write/readback",value.hex())
        for value in (b"",b"\x01\x00",b"\x20"):
            try:
                await led.write_value(value,with_response=True)
            except ATT_Error as exc:
                assert exc.error_code==0x06,repr(exc)
                assert await led.read_value()==b"\x01","Malformed write altered admitted LED state"
                print("STAGE malformed LED write rejected actual ATT",value.hex(),exc.error_code)
            else:
                raise AssertionError(("Malformed LED write accepted",value.hex()))
        await led.write_value(b"\x00",with_response=False)
        # Writes without response still need actual server readback, never assume transport return means acceptance.
        for _ in range(10):
            if await led.read_value()==b"\x00":break
            await asyncio.sleep(.1)
        else:raise AssertionError("Write-without-response LED readback did not converge")
        logs=adb("logcat","-d","-s","CodexMicroService:I","*:S")
        assert "HID keyboard LEDs numLock=true" in logs and "HID keyboard LEDs numLock=false" in logs
        print("STAGE actual accepted NumLock true/false production traces")

        print("STAGE actual UI status after supported RPC",[(n.get("text"),n.get("content-desc")) for n in (await asyncio.to_thread(ui)).iter("node") if "Codex" in (n.get("text","")+n.get("content-desc",""))][:12])
        await conn.disconnect()
        for _ in range(6):
            tree=await asyncio.to_thread(ui)
            if await asyncio.to_thread(click_label,tree,"Stop",{PKG}):break
            await asyncio.sleep(1)
        else:raise AssertionError("No unique enabled Stop button after real GATT session")
        await asyncio.sleep(1)
        await expect_adapter_name(original)
        await start_controller()
        await asyncio.sleep(2)
        await expect_adapter_name(original)
        print("PASS actual Android BLE stack HOGP schema + bonded peer + CCCD + RPC + encrypted LED validation; local name preserved through Start/Stop/Start. Windows host not exercised.")

if __name__=="__main__":
    asyncio.run(main())
