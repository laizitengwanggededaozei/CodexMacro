"""Reference peer reproduces exact 39fee GATT schema; not the Android APK or actual Codex host."""
import asyncio
import ctypes
from ctypes import wintypes as wt
import os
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
    "05010906a1018501050719e029e71500250175019508810295017508810195067508150025650507190029658100c0"
    "0600ff0901a1018506150026ff007508953f09018102953f09029102c0"
    "05010906a1018502051019002affff150026ffff751095018140c0"
)
PNP=bytes.fromhex("023a3060830401")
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


class OwnEditWindow:
    """Created and read by this test process; never type to another window."""
    def __init__(self):
        self.user=ctypes.WinDLL("user32",use_last_error=True)
        u=self.user
        u.CreateWindowExW.restype=wt.HWND
        u.CreateWindowExW.argtypes=[wt.DWORD,wt.LPCWSTR,wt.LPCWSTR,wt.DWORD,ctypes.c_int,ctypes.c_int,ctypes.c_int,ctypes.c_int,wt.HWND,wt.HMENU,wt.HINSTANCE,wt.LPVOID]
        for name,args,restype in [
            ("ShowWindow",[wt.HWND,ctypes.c_int],wt.BOOL),
            ("SetForegroundWindow",[wt.HWND],wt.BOOL),
            ("GetForegroundWindow",[],wt.HWND),
            ("SetFocus",[wt.HWND],wt.HWND),("GetFocus",[],wt.HWND),
            ("GetWindowThreadProcessId",[wt.HWND,ctypes.POINTER(wt.DWORD)],wt.DWORD),
            ("GetWindowTextLengthW",[wt.HWND],ctypes.c_int),
            ("GetWindowTextW",[wt.HWND,wt.LPWSTR,ctypes.c_int],ctypes.c_int),
            ("PeekMessageW",[ctypes.POINTER(wt.MSG),wt.HWND,wt.UINT,wt.UINT,wt.UINT],wt.BOOL),
            ("TranslateMessage",[ctypes.POINTER(wt.MSG)],wt.BOOL),
            ("DispatchMessageW",[ctypes.POINTER(wt.MSG)],ctypes.c_ssize_t),
            ("SendMessageW",[wt.HWND,wt.UINT,wt.WPARAM,wt.LPARAM],ctypes.c_ssize_t),
            ("DestroyWindow",[wt.HWND],wt.BOOL),
            ("GetKeyboardLayout",[wt.DWORD],ctypes.c_void_p),
        ]:
            f=getattr(u,name);f.argtypes=args;f.restype=restype
        self.parent=u.CreateWindowExW(0,"STATIC","CodexMacro disposable HID test",0x00CF0000,100,100,550,180,None,None,None,None)
        if not self.parent:
            raise AssertionError("BLOCKED: cannot create own top-level test window")
        self.edit=u.CreateWindowExW(0,"EDIT","seed|",0x50810080,16,16,500,50,self.parent,None,None,None)
        if not self.edit:
            u.DestroyWindow(self.parent)
            raise AssertionError("BLOCKED: cannot create own edit window")
        u.ShowWindow(self.parent,5)
        u.ShowWindow(self.edit,5)
        u.SetForegroundWindow(self.parent)
        u.SetFocus(self.edit)
        # Only set selection on this process's own control; text after the
        # sentinel must originate from the actual Bluetooth reports.
        u.SendMessageW(self.edit,0x00B1,-1,-1)

    def pump(self):
        msg=wt.MSG()
        while self.user.PeekMessageW(ctypes.byref(msg),None,0,0,1):
            self.user.TranslateMessage(ctypes.byref(msg))
            self.user.DispatchMessageW(ctypes.byref(msg))

    def require_focus(self):
        self.pump()
        owner=wt.DWORD()
        self.user.GetWindowThreadProcessId(self.parent,ctypes.byref(owner))
        assert owner.value==os.getpid(),"BLOCKED: window owner changed"
        assert self.user.GetForegroundWindow()==self.parent and self.user.GetFocus()==self.edit, "BLOCKED: test edit not foreground/focused"

    def value(self):
        self.require_focus()
        buf=ctypes.create_unicode_buffer(self.user.GetWindowTextLengthW(self.edit)+1)
        self.user.GetWindowTextW(self.edit,buf,len(buf))
        return buf.value

    def close(self):
        self.user.DestroyWindow(self.parent)
        self.pump()

async def verify_native_text(peer,reports,subscriptions):
    # Check the actual subscriptions; never force a notification without CCCD.
    assert any(s["ref"]=="0201" and s["notify"] for s in subscriptions), "BLOCKED: no real Unicode CCCD"
    win=OwnEditWindow()
    receipt={"path":"real HOGP -> actual Windows Edit control","rawInputTested":False,"expected":"seed|a你好","before":None,"after":None}
    try:
        await asyncio.sleep(1)
        win.require_focus()
        assert (win.user.GetKeyboardLayout(0) or 0)&0xffff == 0x0409, "BLOCKED: expected US keyboard layout"
        receipt["before"]=win.value()
        assert receipt["before"]=="seed|"
        async def emit(ref,report):
            win.require_focus()
            await peer.notify_subscribers(reports[ref],report)
            # Pump real Windows messages rather than injecting text.
            for _ in range(4):
                await asyncio.sleep(.05)
                win.require_focus()
        # Negative sample: neutral reports must not add any characters.
        await emit("0101",bytes(8))
        await emit("0201",bytes(2))
        assert win.value()=="seed|","Unexpected text after neutral reports"
        # Positive sample: real keyboard usage 'a', then exact UCS-2 HidUnicode
        # report from the production representation. Every nonzero down is
        # followed by all-zero neutral, never Enter or a modifier.
        await emit("0101",bytes.fromhex("0000040000000000"))
        await emit("0101",bytes(8))
        for c in "你好":
            await emit("0201",c.encode("utf-16-le"))
            await emit("0201",bytes(2))
        await asyncio.sleep(.5)
        receipt["after"]=win.value()
        print("STAGE actual Windows edit text",repr(receipt["after"]))
        assert receipt["after"]==receipt["expected"],"Real native Unicode keyboard text mismatch"
        # Release/negative sample after data verifies no duplicate character.
        await emit("0101",bytes(8))
        await emit("0201",bytes(2))
        assert win.value()==receipt["expected"],"Unexpected text after final neutral reports"
        print("PASS actual Windows Edit native HID ASCII+CJK and neutral reports")
    finally:
        (OUT/"native-text-receipt.json").write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding="utf-8")
        win.close()

async def test_reference_hogp_real_windows(bumble_peripheral:Device):
    peer=bumble_peripheral
    peer.pairing_config_factory=lambda c:PairingConfig(sc=True,mitm=False,bonding=True,delegate=PairingDelegate())
    subscriptions=[]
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
        reports[bytes(ref).hex()]=c
        return c
    dis=Service(UUID(0x180A),[char(0x2A29,P.READ,READ,b"Work Louder"),char(0x2A50,P.READ,READ,PNP)])
    hid=Service(UUID(0x1812),[
        char(0x2A4A,P.READ,READ,bytes.fromhex("11010001")),
        char(0x2A4B,P.READ,READ,MAP),
        char(0x2A4C,P.WRITE_WITHOUT_RESPONSE,ENC_WRITE,b"\x00"),
        char(0x2A4E,P.READ|P.WRITE_WITHOUT_RESPONSE,READ|WRITE,b"\x01"),
        report((1,1),8),report((6,1),63),report((6,2),63,True),report((2,1),2)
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
        (OUT/"reference-receipt.json").write_text(json.dumps({"source":"39fee1baa081f1a54e22cd3c03748ccb6bff2d08","peer":"Bumble reference, not Android","pnp":PNP.hex(),"reportMap":MAP.hex(),"paired":paired,"subscriptions":subscriptions,"matchedCollections":matched,"winrtConnectionError":error,"rawInputTested":False},indent=2),encoding="utf-8")
        assert paired,"BLOCKED/FAIL: actual Windows bond not confirmed"
        assert matched,"BLOCKED/FAIL: actual Windows HIDClass/Keyboard peer collection not proved"
        # Do not confuse an ordinary keyboard node with proof of the vendor
        # identity or Unicode input; actual HID usage and input remain distinct.
        assert any(r["class"]=="Keyboard" and r["status"]=="OK" for r in matched), "No proven working Windows keyboard device"
        assert any("303A" in json.dumps(r).upper() and "8360" in json.dumps(r).upper() for r in matched), "No proven vendor/product HID identity"
        assert any(s["ref"]=="0101" and s["notify"] for s in subscriptions), "No real keyboard CCCD receipt"
        print("PASS reference Windows HOGP enumeration and keyboard CCCD; not actual Android")
        await verify_native_text(peer,reports,subscriptions)
    finally:
        if client.is_connected: await client.disconnect()
        try:await client.unpair()
        except Exception as exc: print("Disposable peer cleanup:",repr(exc))
