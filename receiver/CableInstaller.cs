using System.Diagnostics;
using System.IO.Compression;
using System.Net;
using System.Runtime.InteropServices;
using System.Security.Cryptography;

namespace CodexMacro.Receiver;

// End-user initiated download, not a bundled or silent third-party installation.
internal static class CableInstaller
{
    internal const string Website = "https://vb-audio.com/Cable/";
    internal const string PackageUrl = "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack46.zip";
    // Official Pack46, November 2026; checked against actual HTTPS download on 2026-12-24.
    internal const int PackageSize = 1324680;
    internal const string PackageSha256 = "bc44e8974191a5a2427d6c979e2dab08dbb09925f3f435dfa2f0ba3e45b6eb90";
    internal const string SetupName = "VBCABLE_Setup_x64.exe";
    private const string SetupSha256 = "734c35dfa6d98f48782a451633ceb471166ec70d60482fd89a1123d0ee3c4f41";

    internal static bool Supported => RuntimeInformation.OSArchitecture == Architecture.X64;

    internal static void VerifyHash(byte[] bytes, string expected)
    {
        if (!Convert.ToHexString(SHA256.HashData(bytes)).Equals(expected, StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("官方驱动文件校验失败。请重试或从官网手动安装。");
    }

    internal static async Task<byte[]> DownloadAsync(IProgress<int> progress, CancellationToken stop)
    {
        using var client = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false })
        { Timeout = TimeSpan.FromSeconds(30) };
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
        timeout.CancelAfter(TimeSpan.FromMinutes(2));
        var token = timeout.Token;
        try
        {
            using var response = await client.GetAsync(PackageUrl, HttpCompletionOption.ResponseHeadersRead, token);
            if (response.StatusCode != HttpStatusCode.OK)
                throw new IOException($"官网下载失败 (HTTP {(int)response.StatusCode})。");
            if (response.Content.Headers.ContentLength is long declared && declared != PackageSize)
                throw new InvalidDataException("官方驱动文件大小不匹配。");
            await using var input = await response.Content.ReadAsStreamAsync(token);
            using var output = new MemoryStream(PackageSize);
            var buffer = new byte[32768];
            progress.Report(0);
            while (true)
            {
                int count = await input.ReadAsync(buffer, token);
                if (count == 0) break;
                if (output.Length + count > PackageSize)
                    throw new InvalidDataException("官方驱动文件大小不匹配。");
                output.Write(buffer, 0, count);
                progress.Report((int)(output.Length * 100 / PackageSize));
            }
            if (output.Length != PackageSize) throw new InvalidDataException("官方驱动文件不完整。");
            var data = output.ToArray();
            VerifyHash(data, PackageSha256);
            return data;
        }
        catch (OperationCanceledException) when (!stop.IsCancellationRequested)
        {
            throw new IOException("下载超时。请重试。");
        }
    }

    // Pack46 contains flat files only. Reject every unusual path, duplicate, symlink,
    // directory/reparse entry, and excessive expansion before writing. Package hash
    // is checked before extraction by the only production caller.
    internal static void Extract(byte[] zip, string directory)
    {
        using var archive = new ZipArchive(new MemoryStream(zip), ZipArchiveMode.Read);
        if (archive.Entries.Count is 0 or > 64) throw new InvalidDataException("驱动包文件数量异常。");
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        long total = 0;
        foreach (var entry in archive.Entries)
        {
            string name = entry.FullName;
            int unixType = (entry.ExternalAttributes >> 16) & 0xF000;
            if (name.Length == 0 || name != Path.GetFileName(name) ||
                name is "." or ".." || name.IndexOfAny(new[] { '/', '\\', ':', '\0' }) >= 0 ||
                name.EndsWith('.') || name.EndsWith(' ') ||
                name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 ||
                !char.IsAsciiLetterOrDigit(name[0]) ||
                !name.All(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '.' or '-') ||
                (entry.ExternalAttributes & (int)(FileAttributes.ReparsePoint | FileAttributes.Directory)) != 0 ||
                (unixType != 0 && unixType != 0x8000) || !names.Add(name))
                throw new InvalidDataException("驱动包包含异常文件路径。");
            total += entry.Length;
            if (total > 16 * 1024 * 1024) throw new InvalidDataException("驱动包解压大小异常。");
        }
        if (!names.Contains(SetupName)) throw new InvalidDataException("驱动包缺少安装程序。");
        foreach (var entry in archive.Entries)
        {
            entry.ExtractToFile(Path.Combine(directory, entry.FullName), overwrite: false);
        }
    }

    internal static async Task VerifySetupAsync(string path, CancellationToken stop)
    {
        VerifyHash(await File.ReadAllBytesAsync(path, stop), SetupSha256);
        // Windows trust policy verifies the Authenticode signature, not merely the
        // presence of an embedded certificate. Require the reviewed vendor signer.
        const string script = "$ErrorActionPreference='Stop'; " +
            "Import-Module (Join-Path $PSHOME 'Modules\\Microsoft.PowerShell.Security\\Microsoft.PowerShell.Security.psd1') -ErrorAction Stop; " +
            "$s=Get-AuthenticodeSignature -LiteralPath $env:CODEXMACRO_VBCABLE_SETUP; " +
            "$name=if ($null -ne $s.SignerCertificate) { $s.SignerCertificate.GetNameInfo([System.Security.Cryptography.X509Certificates.X509NameType]::SimpleName,$false) }; " +
            "Write-Output ('Status={0}; Publisher={1}; Message={2}' -f $s.Status,$name,$s.StatusMessage); " +
            "if ($s.Status -ne 'Valid' -or $name -ne 'BUREL VINCENT Entrepreneur individuel') { exit 1 }; exit 0";
        var start = new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System),
            @"WindowsPowerShell\v1.0\powershell.exe"))
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        start.ArgumentList.Add("-NoProfile");
        start.ArgumentList.Add("-NonInteractive");
        start.ArgumentList.Add("-EncodedCommand");
        start.ArgumentList.Add(Convert.ToBase64String(System.Text.Encoding.Unicode.GetBytes(script)));
        // Do not let a PowerShell 7 caller or user module path redirect Windows
        // PowerShell 5.1 to a module built for another runtime.
        start.Environment["PSModulePath"] = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System),
            @"WindowsPowerShell\v1.0\Modules");
        start.Environment["CODEXMACRO_VBCABLE_SETUP"] = path;
        using var process = Process.Start(start) ?? throw new IOException("无法验证驱动签名。");
        var output = process.StandardOutput.ReadToEndAsync();
        var error = process.StandardError.ReadToEndAsync();
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
        timeout.CancelAfter(TimeSpan.FromSeconds(45));
        try { await process.WaitForExitAsync(timeout.Token); }
        catch (OperationCanceledException)
        {
            try { process.Kill(); } catch { }
            stop.ThrowIfCancellationRequested();
            throw new IOException("驱动签名验证超时。");
        }
        var receipt = (await output).Trim();
        var detail = (await error).Trim();
        if (process.ExitCode != 0)
            throw new InvalidDataException($"无法确认 VB-Audio 的安装程序签名，请从官网手动安装。 ({receipt} {detail})");
    }

    internal static async Task PrepareAsync(string directory, IProgress<int> progress, CancellationToken stop)
    {
        if (!Supported) throw new PlatformNotSupportedException("本接收器仅验证了 x64 Windows，请从官网手动安装。");
        var package = await DownloadAsync(progress, stop);
        stop.ThrowIfCancellationRequested();
        await Task.Run(() => Extract(package, directory), stop);
        await VerifySetupAsync(Path.Combine(directory, SetupName), stop);
    }

    internal static async Task LaunchSetupAsync(string directory)
    {
        var path = Path.Combine(directory, SetupName);
        // The user explicitly clicked Download and install; normal Windows UAC
        // and the vendor's own setup UI remain responsible for installation.
        using var process = Process.Start(new ProcessStartInfo(path) {
            WorkingDirectory = directory, UseShellExecute = true, Verb = "runas"
        }) ?? throw new IOException("无法启动 VB-Audio 安装程序。");
        await process.WaitForExitAsync();
        if (process.ExitCode != 0) throw new IOException($"安装程序退出 (代码 {process.ExitCode})。");
    }
}
