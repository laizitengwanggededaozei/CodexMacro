#include <winrt/base.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Devices.Enumeration.h>
#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <winrt/Windows.Storage.Streams.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <iomanip>
#include <iostream>
#include <mutex>
#include <thread>
#include <vector>

using namespace winrt;
using namespace Windows::Devices::Enumeration;
using namespace Windows::Devices::Bluetooth;
using namespace Windows::Devices::Bluetooth::GenericAttributeProfile;
using namespace Windows::Storage::Streams;
using Clock = std::chrono::steady_clock;

int wmain(int argc, wchar_t** argv)
{
    init_apartment(apartment_type::multi_threaded);
    const hstring name = argc > 1 ? hstring(argv[1]) : hstring(L"Redmi K70 Ultra");
    try {
        auto list = DeviceInformation::FindAllAsync(BluetoothLEDevice::GetDeviceSelectorFromPairingState(true)).get();
        BluetoothLEDevice device{nullptr};
        for (auto const& entry : list) {
            if (entry.Name() == name) {
                auto candidate = BluetoothLEDevice::FromIdAsync(entry.Id()).get();
                if (candidate && candidate.ConnectionStatus() == BluetoothConnectionStatus::Connected) {
                    device = candidate;
                    break;
                }
            }
        }
        if (!device) { std::wcerr << L"Paired connected device not found. Check phone connection and exact name.\n"; return 1; }
        std::wcout << L"Paired device: " << name.c_str() << L"\n";
        auto services = device.GetGattServicesForUuidAsync(guid(L"{9e6d01a0-b42b-47f4-b688-214b513a1000}"), BluetoothCacheMode::Uncached).get();
        if (services.Status() != GattCommunicationStatus::Success || services.Services().Size() == 0) {
            std::wcerr << L"Probe service unavailable; status " << int(services.Status()) << L"\n"; return 2;
        }
        auto service = services.Services().GetAt(0);
        auto chars = service.GetCharacteristicsForUuidAsync(guid(L"{9e6d01a0-b42b-47f4-b688-214b513a1001}"), BluetoothCacheMode::Uncached).get();
        if (chars.Status() != GattCommunicationStatus::Success || chars.Characteristics().Size() == 0) {
            std::wcerr << L"Probe characteristic unavailable; status " << int(chars.Status()) << L"\n"; return 3;
        }
        auto characteristic = chars.Characteristics().GetAt(0);
        struct Stats {
            std::mutex mutex;
            std::array<bool,250> received{};
            unsigned count = 0, duplicates = 0, invalid = 0;
            bool summary = false;
            unsigned dropped = 0, rejected = 0, failed = 0, highWater = 0;
            Clock::time_point first{}, last{};
            std::vector<double> gaps;
        };
        auto stats = std::make_shared<Stats>();
        auto event = characteristic.ValueChanged([stats](GattCharacteristic const&, GattValueChangedEventArgs const& args) {
            try {
                auto buf = args.CharacteristicValue();
                std::lock_guard guard(stats->mutex);
                if (buf.Length() != 120) { ++stats->invalid; return; }
                auto reader = DataReader::FromBuffer(buf);
                reader.ByteOrder(ByteOrder::LittleEndian);
                auto seq = reader.ReadUInt32();
                if (seq == 0xffffffffU) {
                    stats->dropped = reader.ReadUInt32();
                    stats->rejected = reader.ReadUInt32();
                    stats->failed = reader.ReadUInt32();
                    stats->highWater = reader.ReadUInt32();
                    stats->summary = true;
                    return;
                }
                if (seq >= stats->received.size()) { ++stats->invalid; return; }
                if (stats->received[seq]) { ++stats->duplicates; return; }
                stats->received[seq] = true;
                auto now = Clock::now();
                if (stats->count == 0) stats->first = now;
                else stats->gaps.push_back(std::chrono::duration<double,std::milli>(now - stats->last).count());
                stats->last = now;
                ++stats->count;
            } catch (...) { std::lock_guard guard(stats->mutex); ++stats->invalid; }
        });
        auto status = characteristic.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue::Notify).get();
        if (status != GattCommunicationStatus::Success) {
            characteristic.ValueChanged(event);
            std::wcerr << L"Subscribe failed; status " << int(status) << L"\n";
            return 4;
        }
        std::wcout << L"Subscribed. Switch Codex sessions now for 12 seconds.\n" << std::flush;
        std::this_thread::sleep_for(std::chrono::seconds(12));
        try { characteristic.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue::None).get(); } catch (...) {}
        characteristic.ValueChanged(event);
        std::lock_guard guard(stats->mutex);
        std::sort(stats->gaps.begin(), stats->gaps.end());
        double maxgap = stats->gaps.empty() ? 0 : stats->gaps.back();
        double p95 = stats->gaps.empty() ? 0 : stats->gaps[(stats->gaps.size()-1)*95/100];
        double duration = stats->count > 1 ? std::chrono::duration<double>(stats->last-stats->first).count() : 0;
        std::wcout << std::fixed << std::setprecision(1)
                   << L"Received=" << stats->count << L"/250 Missing=" << 250-stats->count
                   << L" Duplicates=" << stats->duplicates << L" Invalid=" << stats->invalid
                   << L" P95Gap=" << p95 << L"ms MaxGap=" << maxgap << L"ms"
                   << L" Span=" << duration << L"s\n";
        if (stats->summary) {
            std::wcout << L"SenderQueueDrops=" << stats->dropped << L" SenderRejected=" << stats->rejected
                       << L" SenderCallbackErrors=" << stats->failed << L" SenderQueueHighWater=" << stats->highWater << L"\n";
        } else std::wcout << L"Sender summary missing\n";
        return stats->count == 250 && stats->invalid == 0 && stats->duplicates == 0 && stats->summary && stats->dropped == 0 && stats->rejected == 0 && stats->failed == 0 ? 0 : 5;
    } catch (hresult_error const& e) {
        std::wcerr << L"WinRT error: " << e.message().c_str() << L" (0x" << std::hex << uint32_t(e.code()) << L")\n";
        return 6;
    }
}
