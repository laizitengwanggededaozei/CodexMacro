"""Reference peer reproduces LED candidate GATT schema; not Android APK or actual Codex host."""
import asyncio
import json
import pathlib
import subprocess

from bumble import data_types
from bumble.core import UUID
from bumble.device import Device
from bumble.gatt import Characteristic, Descriptor, Service
from bumble.pairing import PairingConfig, PairingDelegate
from bleak import BleakClient
from winrt.windows.devices.bluetooth import BluetoothLEDevice
from winrt.windows.devices.enumeration import DeviceInformation
from tests.integration.conftest import configure_and_power_on_bumble_peripheral, find_ble_device

OUT=pathlib.Path("../evidence")
MAP=bytes.fromhex(
    "05010906a1018501050719e029e7150025017501950881029501750881019506750815002565050719002965810005081901290515002501750195059102750395019103c0"
    "0600ff0901a1018506150026ff007508953f09018102953f09029102c0"
    "05010906a1018502051019002affff150026ffff751095018140c0"
)
PNP=bytes.fromhex("023a3060830501")
P=Characteristic.Properties
A=Characteristic.Permissions
READ=A.READABLE
WRITE=A.WRITEABLE
ENC_READ=READ|A.READ_REQUIRES_ENCRYPTION
ENC_WRITE=WRITE|A.WRITE_REQUIRES_ENCRYPTION

def char(uuid, props, perms, value):
    return Characteristic(UUID(uuid),props,perms,value)

def pnp_snapshot():
    command=r"""
    $ErrorActionPreference='Stop'
    $rows=@(Get-PnpDevice -PresentOnly | Where-Object { $_.Class -in 'HIDClass','Keyboard','Bluetooth' } | ForEach-Object {
      $dev=$_
      $ids=@(Get-PnpDeviceProperty -InstanceId $dev.InstanceId -KeyName DEVPKEY_Device_HardwareIds -ErrorAction SilentlyContinue | ForEach-Object Data)
      $compat=@(Get-PnpDeviceProperty -InstanceId $dev.InstanceId -KeyName DEVPKEY_Device_CompatibleIds -ErrorAction SilentlyContinue | ForEach-Object Data)
      $parent=@(Get-PnpDeviceProperty -InstanceId $dev.InstanceId -KeyName DEVPKEY_Device_Parent -ErrorAction SilentlyContinue | ForEach-Object Data)
      [pscustomobject]@{status=$dev.Status;class=$dev.Class;name=$dev.FriendlyName;id=$dev.InstanceId;hardwareIds=$ids;compatibleIds=$compat;parent=$parent}
    })
    ConvertTo-Json -InputObject $rows -Depth 5 -Compress
    """
    result=subprocess.run(["powershell.exe","-NoProfile","-NonInteractive","-Command",command],capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=30)
    assert result.returncode==0,result.stderr
    return json.loads(result.stdout)


async def test_reference_hogp_real_windows(bumble_peripheral:Device):
    peer=bumble_peripheral
    peer.pairing_config_factory=lambda c:PairingConfig(sc=True,mitm=False,bonding=True,delegate=PairingDelegate())
    subscriptions=[]
    led_writes=[]
    reports={}
    def report(ref,size,output=False):
        c=Characteristic(UUID(0x2A4D),
            P.READ|P.WRITE|P.WRITE_WITHOUT_RESPONSE if output else P.READ|P.NOTIFY,
            ENC_READ|ENC_WRITE if output else ENC_READ,
            bytes(size),
            [Descriptor(UUID(0x2908),READ,bytes(ref))])
        if not output:
            c.descriptors=list(c.descriptors)+[Descriptor(UUID(0x2902),ENC_READ|ENC_WRITE,peer.gatt_server.make_descriptor_value(c))]
            def on_sub(bearer,notify,indicate):
                row={"ref":bytes(ref).hex(),"notify":bool(notify),"indicate":bool(indicate)}
                subscriptions.append(row);print("Actual Windows subscription callback",row)
            c.on(Characteristic.EVENT_SUBSCRIPTION,on_sub)
        if ref==(1,2):
            def on_led_write(connection,value):
                row={"bytes":bytes(value).hex(),"encrypted":bool(connection.encryption)}
                led_writes.append(row);print("Actual Windows keyboard LED output write",row)
            c.on(Characteristic.EVENT_WRITE,on_led_write)
        reports[bytes(ref).hex()]=c
        return c
    dis=Service(UUID(0x180A),[char(0x2A29,P.READ,READ,b"Work Louder"),char(0x2A50,P.READ,READ,PNP)])
    hid=Service(UUID(0x1812),[
        char(0x2A4A,P.READ,READ,bytes.fromhex("11010001")),
        char(0x2A4B,P.READ,READ,MAP),
        char(0x2A4C,P.WRITE_WITHOUT_RESPONSE,ENC_WRITE,b"\x00"),
        char(0x2A4E,P.READ|P.WRITE_WITHOUT_RESPONSE,READ|WRITE,b"\x01"),
        report((1,1),8),report((6,1),63),report((6,2),63,True),report((2,1),2),report((1,2),1,True)
    ])
    battery=Service(UUID(0x180F),[char(0x2A19,P.READ|P.NOTIFY,READ,b"\x64")])
    before=await asyncio.to_thread(pnp_snapshot)
    (OUT/"pnp-before.json").write_text(json.dumps(before,indent=2),encoding="utf-8")
    await configure_and_power_on_bumble_peripheral(peer,
        [data_types.CompleteListOf16BitServiceUUIDs([UUID(0x1812)])],
        [dis,hid,battery])
    target=await find_ble_device(peer)
    print("STAGE Windows in-box scan found 1812 reference advertising peer")
    client=BleakClient(target,pair=True,timeout=35)
    error=None
    try:
        # Bleak WinRT only creates its requester during connect; pair=True
        # performs actual WinRT pairing before GATT service discovery.
        # HID services may be reserved by the OS, so PnP remains independent.
        try:
            await client.connect()
            print("STAGE WinRT GATT services", [s.uuid for s in client.services])
        except Exception as exc:
            print("WinRT GATT connection not established:",repr(exc))
            error=repr(exc)
        requester = await BluetoothLEDevice.from_bluetooth_address_async(int(target.address.replace(":",""),16))
        paired = False
        if requester is not None:
            try:
                info=await DeviceInformation.create_from_id_async(requester.device_information.id)
                paired=bool(info.pairing.is_paired)
            finally:
                requester.close()
        print("STAGE actual Windows DeviceInformation paired=",paired)
        old={r["id"] for r in before}
        addr=target.address.replace(":","").upper()
        matched=[]
        after=[]
        for _ in range(12):
            after=await asyncio.to_thread(pnp_snapshot)
            new=[r for r in after if r["id"] not in old and r["class"] in ("Keyboard","HIDClass")]
            matched=[r for r in new if addr in json.dumps(r).upper() or ("303A" in json.dumps(r).upper() and "8360" in json.dumps(r).upper())]
            if matched:
                break
            await asyncio.sleep(2)
        (OUT/"pnp-after.json").write_text(json.dumps(after,indent=2),encoding="utf-8")
        print("STAGE PnP reference-peer matched collections:",matched)
        (OUT/"reference-receipt.json").write_text(json.dumps({"source":"40fd8bcd305dd742c6b22add2640e91d0f27302d","peer":"Bumble reference, not Android","pnp":PNP.hex(),"reportMap":MAP.hex(),"paired":paired,"subscriptions":subscriptions,"matchedCollections":matched,"winrtConnectionError":error,"rawInputTested":False},indent=2),encoding="utf-8")
        assert paired,"BLOCKED/FAIL: actual Windows bond not confirmed"
        assert matched,"BLOCKED/FAIL: actual Windows HIDClass/Keyboard peer collection not proved"
        # Do not confuse an ordinary keyboard node with proof of the vendor
        # identity or Unicode input; actual HID usage and input remain distinct.
        assert any(r["class"]=="Keyboard" and r["status"]=="OK" for r in matched), "No proven working Windows keyboard device"
        assert any("303A" in json.dumps(r).upper() and "8360" in json.dumps(r).upper() and "REV&0105" in json.dumps(r).upper() for r in matched), "No proven vendor/product HID identity and exact LED revision"
        assert any(s["ref"]=="0101" and s["notify"] for s in subscriptions), "No real keyboard CCCD receipt"
        print("PASS reference Windows HOGP enumeration and keyboard CCCD; not actual Android")
        for _ in range(20):
            if led_writes: break
            await asyncio.sleep(.5)
        (OUT/"led-output-receipt.json").write_text(json.dumps({"writes":led_writes,"actualPeer":target.address,"osKeyboardStateChanged":False},indent=2),encoding="utf-8")
        assert led_writes,"BLOCKED: Windows in-box HID did not write keyboard LED output in bounded headless observation"
        assert all(row["encrypted"] and len(bytes.fromhex(row["bytes"]))==1 and (int(row["bytes"],16)&0xe0)==0 for row in led_writes),led_writes
        assert reports["0102"].value == bytes.fromhex(led_writes[-1]["bytes"]), "actual LED characteristic value not updated"
        print("PASS reference peer received actual Windows encrypted keyboard LED output and stored last value")
    finally:
        if client.is_connected: await client.disconnect()
        try:await client.unpair()
        except Exception as exc: print("Disposable peer cleanup:",repr(exc))
