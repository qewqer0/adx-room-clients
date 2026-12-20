using MajdataPlay.IO.Storage;
using SkiaSharp;
using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Produces and validates single-song ZIPs without extracting arbitrary paths.</summary>
    internal static class LanChartPackage
    {
        /// <summary>The protocol's compressed size limit.</summary>
        internal const int MaxPackageBytes = 24 * 1024 * 1024;
        /// <summary>The maximum optional image retained by the client.</summary>
        internal const int MaxCoverBytes = 4 * 1024 * 1024;
        /// <summary>The metadata size limit shared with the room service.</summary>
        private const int MaxChartBytes = 256 * 1024;
        /// <summary>The total expanded size limit.</summary>
        private const long MaxExpandedBytes = 64 * 1024 * 1024;
        /// <summary>The number of extracted charts kept in the private LAN cache.</summary>
        private const int MaxCachedCharts = 4;
        /// <summary>The persistent folder for charts verified by their cloud content hash.</summary>
        private const string CloudChartDirectory = "CloudRoomCharts";

        /// <summary>Packages only the original Simai file, track, and optional image.</summary>
        /// <param name="song">The local song selected by the host.</param>
        /// <param name="token">Cancels the file copies.</param>
        /// <returns>A deterministic room ZIP for the selected song.</returns>
        /// <exception cref="InvalidDataException">A mandatory file is missing or exceeds the size limit.</exception>
        internal static byte[] Create(SongDetail song, CancellationToken token)
        {
            return Create(song, false, token).Bytes;
        }

        /// <summary>Packs a chart and optionally hashes the original resources during the same copy.</summary>
        /// <param name="song">The local song selected by the host.</param>
        /// <param name="hashContent">Whether to generate the canonical cloud manifest digest.</param>
        /// <param name="token">Cancels the file copies.</param>
        /// <returns>The room ZIP and optional content hash.</returns>
        internal static (byte[] Bytes, string? Content) Create(SongDetail song, bool hashContent, CancellationToken token)
        {
            var files = song.GetLanFiles();
            var trackName = files.Track.Entry?.Name.ToLowerInvariant() ?? string.Empty;
            if (!SongStorage.SupportedTrackFileNames.Contains(trackName))
            {
                throw new InvalidDataException("The selected song has no supported audio track.");
            }
            var manifest = hashContent ? new SortedDictionary<string, string>(StringComparer.Ordinal) : null;
            using var output = new MemoryStream();
            using (var zip = new ZipArchive(output, ZipArchiveMode.Create, true))
            {
                AddFile(zip, files.Chart, SongStorage.ChartFileName, MaxChartBytes, CompressionLevel.Fastest, manifest, token);
                var audioCompression = trackName.EndsWith(".wav", StringComparison.Ordinal) ? CompressionLevel.Fastest :
                    CompressionLevel.NoCompression;
                AddFile(zip, files.Track, trackName, MaxPackageBytes, audioCompression, manifest, token);
                if (files.Cover is { } cover && cover.Entry is { Length: > 0 and <= MaxCoverBytes } entry)
                {
                    AddFile(zip, cover, entry.Name.ToLowerInvariant(), MaxCoverBytes, CompressionLevel.NoCompression, manifest, token);
                }
            }
            if (output.Length > MaxPackageBytes)
            {
                throw new InvalidDataException("The song package exceeds 24 MiB.");
            }
            var content = manifest is null ? null : LanRoomClient.Hash(Encoding.UTF8.GetBytes(string.Concat(manifest.Values)));
            return (output.ToArray(), content);
        }

        /// <summary>Creates the optional JPEG in an ADX vote without changing the frozen ZIP or its hash.</summary>
        /// <param name="package">The candidate's locally generated package.</param>
        /// <returns>At most 4800 Base64 characters, or null when no usable cover is available.</returns>
        internal static string? CreateThumbnail(byte[] package)
        {
            try
            {
                using var zip = new ZipArchive(new MemoryStream(package, false), ZipArchiveMode.Read);
                var cover = zip.GetEntry("bg.jpg") ?? zip.GetEntry("bg.png");
                if (cover == null || cover.Length is <= 0 or > MaxCoverBytes)
                {
                    return null;
                }
                using var stream = cover.Open();
                using var data = SKData.Create(stream);
                using var codec = SKCodec.Create(data);
                if (codec == null || codec.Info.Width <= 0 || codec.Info.Height <= 0)
                {
                    return null;
                }
                var longest = Math.Max(codec.Info.Width, codec.Info.Height);
                var size = codec.GetScaledDimensions(Math.Min(1f, 160f / longest));
                if (size.Width <= 0 || size.Height <= 0 || (long)size.Width * size.Height > 16777216)
                {
                    return null;
                }
                var info = new SKImageInfo(size.Width, size.Height, SKColorType.Rgba8888, SKAlphaType.Premul);
                using var source = SKBitmap.Decode(codec, info);
                if (source == null)
                {
                    return null;
                }
                var scale = Math.Min(1d, 72d / Math.Max(size.Width, size.Height));
                var target = new SKSizeI(Math.Max(1, (int)Math.Round(size.Width * scale)),
                    Math.Max(1, (int)Math.Round(size.Height * scale)));
                using var small = source.Resize(target, new SKSamplingOptions(SKFilterMode.Linear));
                if (small != null)
                {
                    foreach (var quality in new[] { 75, 52, 30 })
                    {
                        using var jpeg = small.Encode(SKEncodedImageFormat.Jpeg, quality);
                        if (jpeg != null && jpeg.Size is > 0 and <= 3600)
                        {
                            return Convert.ToBase64String(jpeg.ToArray());
                        }
                    }
                }
            }
            catch (Exception error) when (error is IOException or InvalidDataException or ArgumentException or InvalidOperationException or NotSupportedException)
            {
                // A missing or unreadable picture must not prevent a vote.
            }
            return null;
        }

        /// <summary>Checks the compressed and decoded bounds before creating a texture for a remote vote.</summary>
        /// <param name="encoded">The optional thumbnail from the candidate.</param>
        /// <returns>Small JPEG bytes, or null for a text-only nomination.</returns>
        internal static byte[]? ReadThumbnail(string? encoded)
        {
            if (encoded is not { Length: > 0 and <= 4800 })
            {
                return null;
            }
            try
            {
                var bytes = Convert.FromBase64String(encoded);
                if (bytes.Length < 4 || bytes[0] != 0xff || bytes[1] != 0xd8)
                {
                    return null;
                }
                var info = SKBitmap.DecodeBounds(bytes);
                return info.Width is > 0 and <= 128 && info.Height is > 0 and <= 128 ? bytes : null;
            }
            catch (Exception error) when (error is FormatException or ArgumentException or InvalidOperationException)
            {
                return null;
            }
        }

        /// <summary>Hashes a canonical resource manifest independently of ZIP layout and compression.</summary>
        /// <param name="bytes">The deterministic chart package, or a verified package from the server.</param>
        /// <param name="token">Cancels the manifest calculation between entries.</param>
        /// <returns>The hexadecimal SHA-256 digest of the canonical manifest.</returns>
        internal static string ContentHash(byte[] bytes, CancellationToken token)
        {
            using var zip = new ZipArchive(new MemoryStream(bytes, false), ZipArchiveMode.Read);
            var (chart, track, cover) = SelectEntries(zip);
            var entries = cover is null ? new[] { chart, track } : new[] { chart, track, cover };
            if (zip.Entries.Count != entries.Length)
            {
                throw new InvalidDataException("Unexpected files in the cloud chart package.");
            }
            var manifest = new StringBuilder();
            foreach (var entry in entries.OrderBy(x => x.FullName, StringComparer.Ordinal))
            {
                token.ThrowIfCancellationRequested();
                using var stream = entry.Open();
                using var sha = SHA256.Create();
                using var hashed = new CryptoStream(Stream.Null, sha, CryptoStreamMode.Write);
                if (CopyBounded(stream, hashed, checked((int)entry.Length), token) != entry.Length)
                {
                    throw new InvalidDataException("A cloud chart resource has an invalid length.");
                }
                hashed.FlushFinalBlock();
                var digest = BitConverter.ToString(sha.Hash!).Replace("-", string.Empty).ToLowerInvariant();
                manifest.Append(entry.FullName).Append('\t').Append(entry.Length.ToString(CultureInfo.InvariantCulture))
                    .Append('\t').Append(digest).Append('\n');
            }
            return LanRoomClient.Hash(Encoding.UTF8.GetBytes(manifest.ToString()));
        }

        /// <summary>Returns the already validated extraction for the cloud content or LAN package hash.</summary>
        /// <param name="hash">The current chart identifier.</param>
        /// <param name="token">Cancels loading the metadata.</param>
        /// <param name="cloud">Whether the identifier is a cloud content hash.</param>
        /// <returns>The cached song, if present.</returns>
        internal static SongDetail? OpenCached(string hash, CancellationToken token, bool cloud = false)
        {
            var directory = FindCachedDirectory(hash, cloud);
            return directory is null ? null : SongDetail.Load(directory, null, token);
        }

        /// <summary>Reads the exact cover already packaged for the current chart.</summary>
        /// <param name="hash">The current chart identifier.</param>
        /// <param name="token">Cancels the bounded file read.</param>
        /// <param name="cloud">Whether the identifier is a cloud content hash.</param>
        /// <returns>The encoded cover if present, otherwise null.</returns>
        internal static byte[]? ReadCachedCover(string hash, CancellationToken token, bool cloud)
        {
            var directory = FindCachedDirectory(hash, cloud);
            var cover = directory?.FindFile("bg.png") ?? directory?.FindFile("bg.jpg");
            if (cover is null)
            {
                return null;
            }
            using var input = cover.OpenRead();
            using var output = new MemoryStream();
            CopyBounded(input, output, MaxCoverBytes, token);
            return output.ToArray();
        }

        /// <summary>Finds the local extraction by the appropriate verified identity.</summary>
        /// <param name="hash">The lowercase SHA-256 key.</param>
        /// <param name="cloud">Whether to check the persistent cloud cache first.</param>
        /// <returns>The cached directory, when present.</returns>
        /// <exception cref="InvalidDataException">The supplied key is not a SHA-256 fingerprint.</exception>
        private static StorageDirectory? FindCachedDirectory(string hash, bool cloud)
        {
            if (!LanRoomClient.IsHash(hash))
            {
                throw new InvalidDataException("Invalid room package fingerprint.");
            }
            var directory = cloud ? MajEnv.PersistentDirectory.FindDirectory(CloudChartDirectory)?.FindDirectory(hash) : null;
            return directory ?? MajEnv.CacheDirectory.FindDirectory("LanRooms")?.FindDirectory(hash);
        }

        /// <summary>Verifies a package before exposing a playable directory to the game.</summary>
        /// <param name="bytes">The downloaded ZIP.</param>
        /// <param name="hash">The SHA-256 announced in the room snapshot.</param>
        /// <param name="token">Cancels verification and extraction.</param>
        /// <returns>A song at the committed cache location.</returns>
        /// <param name="contentHash">The optional verified cloud resource-manifest digest.</param>
        /// <exception cref="InvalidDataException">The ZIP, chart files, or announced digest are invalid.</exception>
        internal static SongDetail Import(byte[] bytes, string hash, CancellationToken token, string? contentHash = null)
        {
            if (bytes.Length is 0 or > MaxPackageBytes || !LanRoomClient.IsHash(hash) || LanRoomClient.Hash(bytes) != hash)
            {
                throw new InvalidDataException("The downloaded song does not match the room package.");
            }
            if (contentHash is not null && (!LanRoomClient.IsHash(contentHash) || ContentHash(bytes, token) != contentHash))
            {
                throw new InvalidDataException("The chart content does not match the room manifest.");
            }
            var cacheId = contentHash ?? hash;
            using var zip = new ZipArchive(new MemoryStream(bytes, false), ZipArchiveMode.Read);
            var (chart, track, cover) = SelectEntries(zip);
            var root = contentHash is null ? MajEnv.CacheDirectory.CreateDirectory("LanRooms") :
                MajEnv.PersistentDirectory.CreateDirectory(CloudChartDirectory);
            var known = root.FindDirectory(cacheId);
            if (known is not null)
            {
                return SongDetail.Load(known, null, token);
            }
            if (contentHash is null)
            {
                foreach (var old in root.EnumerateEntries().Where(e => e.IsDirectory &&
                        (LanRoomClient.IsHash(e.Name) || e.Name.StartsWith("incoming-", StringComparison.Ordinal)))
                    .OrderByDescending(e => e.LastWriteTimeUtc).Skip(MaxCachedCharts - 1).ToArray())
                {
                    new StorageDirectory(root.FileSystem, old.Location).Delete(true);
                }
            }
            var temporary = root.CreateDirectory("incoming-" + Guid.NewGuid().ToString("N"));
            var committed = false;
            try
            {
                Extract(chart, temporary, SongStorage.ChartFileName, MaxChartBytes, token);
                Extract(track, temporary, "track" + Path.GetExtension(track.Name).ToLowerInvariant(), MaxPackageBytes, token);
                if (cover is not null)
                {
                    Extract(cover, temporary, cover.Name.EndsWith(".png", StringComparison.OrdinalIgnoreCase)
                        ? "bg.png" : "bg.jpg", MaxCoverBytes, token);
                }
                using (SongDetail.Load(temporary, null, token))
                {
                    // Validate metadata before publishing the directory.
                }
                token.ThrowIfCancellationRequested();
                var directory = temporary.Rename(cacheId);
                committed = true;
                return SongDetail.Load(directory, null, token);
            }
            finally
            {
                if (!committed)
                {
                    temporary.Delete(true);
                }
            }
        }

        /// <summary>Validates ZIP entries and resolves one chart and the adjacent resources.</summary>
        /// <param name="zip">The downloaded archive.</param>
        /// <returns>The chart, one audio track, and optional background image.</returns>
        /// <exception cref="InvalidDataException">The archive's layout or declared sizes are invalid.</exception>
        private static (ZipArchiveEntry Chart, ZipArchiveEntry Track, ZipArchiveEntry? Cover) SelectEntries(ZipArchive zip)
        {
            if (zip.Entries.Count > 256)
            {
                throw new InvalidDataException("The song package contains too many files.");
            }
            long bytes = 0;
            var files = new Dictionary<string, ZipArchiveEntry>(StringComparer.OrdinalIgnoreCase);
            foreach (var entry in zip.Entries)
            {
                var name = entry.FullName;
                var parts = name.TrimEnd('/').Split('/');
                if (name.Contains('\\') || name.Contains(':') || parts.Any(part => part is "" or "." or "..") ||
                    ((entry.ExternalAttributes >> 16) & 0xf000) == 0xa000 || entry.Length > MaxExpandedBytes - bytes)
                {
                    throw new InvalidDataException("Invalid path, link, or expanded size in the song package.");
                }
                bytes += entry.Length;
                if (!name.EndsWith("/", StringComparison.Ordinal) && !files.TryAdd(name, entry))
                {
                    throw new InvalidDataException("The song package contains duplicate entries.");
                }
            }
            var charts = files.Values.Where(entry => entry.Name.Equals(SongStorage.ChartFileName, StringComparison.OrdinalIgnoreCase)).ToArray();
            if (charts.Length != 1 || charts[0].Length is 0 or > MaxChartBytes)
            {
                throw new InvalidDataException("The package must contain exactly one valid maidata.txt.");
            }
            var chart = charts[0];
            var parent = chart.FullName[..^chart.Name.Length];
            var adjacent = files.Values.Where(entry => entry.FullName.Equals(parent + entry.Name, StringComparison.OrdinalIgnoreCase)).ToArray();
            var tracks = adjacent.Where(entry => MajEnv.SupportedAudioFormats.Contains(Path.GetExtension(entry.Name).ToLowerInvariant())).ToArray();
            var track = tracks.Length == 1 ? tracks[0] : tracks.SingleOrDefault(entry =>
                Path.GetFileNameWithoutExtension(entry.Name).Equals("track", StringComparison.OrdinalIgnoreCase));
            if (track is null || track.Length is 0 or > MaxPackageBytes)
            {
                throw new InvalidDataException("The package must contain one playable audio track.");
            }
            var cover = adjacent.FirstOrDefault(entry => SongStorage.SupportedCoverFileNames.Contains(entry.Name.ToLowerInvariant())
                && entry.Length is > 0 and <= MaxCoverBytes);
            return (chart, track, cover);
        }

        /// <summary>Copies a source file to one canonical ZIP path with a stable timestamp.</summary>
        /// <param name="zip">The destination archive.</param>
        /// <param name="file">The authoritative source handle.</param>
        /// <param name="name">The canonical archive path.</param>
        /// <param name="limit">The maximum file length.</param>
        /// <param name="compression">The compression suited to the source format.</param>
        /// <param name="manifest">An optional accumulator for hashes of the uncompressed contents.</param>
        /// <param name="token">Cancels the copy.</param>
        private static void AddFile(ZipArchive zip, StorageFile file, string name, int limit, CompressionLevel compression,
            SortedDictionary<string, string>? manifest, CancellationToken token)
        {
            var entry = zip.CreateEntry(name, compression);
            entry.LastWriteTime = new DateTimeOffset(2000, 1, 1, 0, 0, 0, TimeSpan.Zero);
            using var input = file.OpenRead();
            using var output = entry.Open();
            if (manifest is null)
            {
                CopyBounded(input, output, limit, token);
                return;
            }
            using var sha = SHA256.Create();
            using var hashed = new CryptoStream(output, sha, CryptoStreamMode.Write, leaveOpen: true);
            var length = CopyBounded(input, hashed, limit, token);
            hashed.FlushFinalBlock();
            var digest = BitConverter.ToString(sha.Hash!).Replace("-", string.Empty).ToLowerInvariant();
            manifest.Add(name, name + "\t" + length.ToString(CultureInfo.InvariantCulture) + "\t" + digest + "\n");
        }

        /// <summary>Writes one approved ZIP entry under a fixed local filename.</summary>
        /// <param name="entry">The previously selected archive entry.</param>
        /// <param name="directory">The staging directory.</param>
        /// <param name="name">A fixed local filename.</param>
        /// <param name="limit">The maximum accepted expanded file length.</param>
        /// <param name="token">Cancels the copy.</param>
        private static void Extract(ZipArchiveEntry entry, StorageDirectory directory, string name, int limit, CancellationToken token)
        {
            using var input = entry.Open();
            using var output = directory.CreateFile(name).OpenWrite();
            if (CopyBounded(input, output, limit, token) != entry.Length)
            {
                throw new InvalidDataException("A song package entry has an invalid size.");
            }
        }

        /// <summary>Copies a stream with a hard byte limit, regardless of declared length.</summary>
        /// <param name="input">The source stream.</param>
        /// <param name="output">The destination stream.</param>
        /// <param name="limit">The maximum accepted length.</param>
        /// <param name="token">Cancels the copy.</param>
        /// <returns>The number of bytes copied.</returns>
        /// <exception cref="InvalidDataException">The source is empty or exceeded the limit.</exception>
        private static int CopyBounded(Stream input, Stream output, int limit, CancellationToken token)
        {
            var buffer = new byte[64 * 1024];
            var total = 0;
            while (true)
            {
                token.ThrowIfCancellationRequested();
                var count = input.Read(buffer, 0, buffer.Length);
                if (count == 0)
                {
                    break;
                }
                total += count;
                if (total > limit)
                {
                    throw new InvalidDataException("A song file exceeds the room limit.");
                }
                output.Write(buffer, 0, count);
            }
            return total > 0 ? total : throw new InvalidDataException("A required song file is empty.");
        }

        /// <summary>Validated lengths and SHA-256 values of the two playable files, independent of the ZIP.</summary>
        internal readonly record struct LibraryPair(string Chart, string Track, long ChartSize, long TrackSize);

        /// <summary>Checks imported collections off the main thread before obtaining any download ticket.</summary>
        internal static bool ContainsPair(StorageDirectory root, LibraryPair wanted, CancellationToken token)
        {
            var pending = new Stack<(StorageDirectory Directory, int Depth)>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            pending.Push((root, 0));
            while (pending.Count != 0)
            {
                token.ThrowIfCancellationRequested();
                var (directory, depth) = pending.Pop();
                if (!seen.Add(directory.Location))
                {
                    continue;
                }
                try
                {
                    var entries = directory.EnumerateEntries().ToArray();
                    if (MatchesPair(directory, entries, wanted, token))
                    {
                        return true;
                    }
                    foreach (var entry in entries)
                    {
                        if (depth < 20 && entry.IsDirectory && !entry.IsHidden &&
                            !entry.Name.StartsWith("incoming-", StringComparison.Ordinal))
                        {
                            pending.Push((new StorageDirectory(directory.FileSystem, entry.Location), depth + 1));
                        }
                    }
                }
                catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidDataException)
                {
                    // A removed SD card or unreadable song must not hide other matches.
                }
            }
            return false;
        }

        /// <summary>Selects the actual playable pair. Never match a title, cover, ZIP name or archive hash.</summary>
        private static bool MatchesPair(StorageDirectory directory, FileSystemEntry[] entries, LibraryPair wanted,
            CancellationToken token)
        {
            FileSystemEntry? text = null;
            FileSystemEntry? track = null;
            foreach (var item in entries)
            {
                if (item.IsDirectory)
                {
                    continue;
                }
                if (item.Name.Equals(SongStorage.ChartFileName, StringComparison.OrdinalIgnoreCase))
                {
                    if (text != null)
                    {
                        return false;
                    }
                    text = item;
                }
                else if (SongStorage.SupportedTrackFileNames.Contains(item.Name, StringComparer.OrdinalIgnoreCase))
                {
                    if (track != null)
                    {
                        return false;
                    }
                    track = item;
                }
            }
            if (text == null || track == null || text.Length is > 0 && text.Length != wanted.ChartSize ||
                track.Length is > 0 && track.Length != wanted.TrackSize)
            {
                return false;
            }
            return MatchesLibraryFile(new StorageFile(directory.FileSystem, text.Location), wanted.ChartSize, wanted.Chart, token)
                && MatchesLibraryFile(new StorageFile(directory.FileSystem, track.Location), wanted.TrackSize, wanted.Track, token);
        }

        /// <summary>Verifies the exact number of bytes as well as the digest on storage backends without lengths.</summary>
        private static bool MatchesLibraryFile(StorageFile file, long size, string digest, CancellationToken token)
        {
            if (size <= 0 || size > MaxPackageBytes)
            {
                return false;
            }
            token.ThrowIfCancellationRequested();
            using var stream = file.OpenRead();
            using var sha = SHA256.Create();
            using var hash = new CryptoStream(Stream.Null, sha, CryptoStreamMode.Write, true);
            if (CopyBounded(stream, hash, (int)size, token) != size)
            {
                return false;
            }
            hash.FlushFinalBlock();
            return string.Equals(BitConverter.ToString(sha.Hash!).Replace("-", string.Empty), digest,
                StringComparison.OrdinalIgnoreCase);
        }

        /// <summary>Installs the playable files into a permanent Maj collection, never the temporary room cache.</summary>
        /// <param name="bytes">One bounded library ZIP download.</param>
        /// <param name="token">Cancellation requested before committing the chart.</param>
        /// <param name="expected">Optional authenticated metadata received before this download.</param>
        /// <returns>Content folder and whether a new chart was committed.</returns>
        internal static (string Key, bool Added) InstallLibrary(byte[] bytes, CancellationToken token, LibraryPair? expected = null)
        {
            if (bytes.Length is 0 or > MaxPackageBytes)
            {
                throw new InvalidDataException("Invalid library package size.");
            }
            token.ThrowIfCancellationRequested();
            using var archive = new ZipArchive(new MemoryStream(bytes, false), ZipArchiveMode.Read);
            var (chart, track, cover) = SelectEntries(archive);
            var root = MajEnv.ChartDirectory.CreateDirectory("Online");
            var stage = root.CreateDirectory("incoming-" + Guid.NewGuid().ToString("N"));
            var committed = false;
            try
            {
                var trackName = "track" + Path.GetExtension(track.Name).ToLowerInvariant();
                if (!SongStorage.SupportedTrackFileNames.Contains(trackName))
                {
                    throw new InvalidDataException("Unsupported track format.");
                }
                var textHash = ExtractLibraryFile(chart, stage, SongStorage.ChartFileName, MaxChartBytes, token);
                var audioHash = ExtractLibraryFile(track, stage, trackName, MaxPackageBytes, token);
                var pair = new LibraryPair(textHash, audioHash, chart.Length, track.Length);
                if (expected is { } reference && reference != pair)
                {
                    throw new InvalidDataException("The library changed during the download.");
                }
                // A library id may identify a file inside another ZIP. Deduplicate the playable pair instead.
                var key = LanRoomClient.Hash(Encoding.ASCII.GetBytes(textHash + audioHash));
                var known = root.FindDirectory(key);
                if (known != null)
                {
                    if (MatchesPair(known, known.EnumerateEntries().ToArray(), pair, token))
                    {
                        using var existing = SongDetail.Load(known, null, token);
                        return (key, false);
                    }
                    // The old directory now contains a player's edit. Keep both versions.
                    key = LanRoomClient.Hash(Encoding.ASCII.GetBytes(key + Guid.NewGuid().ToString("N")));
                }
                if (cover != null)
                {
                    Extract(cover, stage, cover.Name.EndsWith(".png", StringComparison.OrdinalIgnoreCase)
                        ? "bg.png" : "bg.jpg", MaxCoverBytes, token);
                }
                using (SongDetail.Load(stage, null, token))
                {
                    // Keep invalid metadata out of the live collection.
                }
                token.ThrowIfCancellationRequested();
                stage.Rename(key);
                committed = true;
                return (key, true);
            }
            finally
            {
                if (!committed)
                {
                    stage.Delete(true);
                }
            }
        }

        /// <summary>Hashes the exact bytes written while extracting one whitelisted chart file.</summary>
        private static string ExtractLibraryFile(ZipArchiveEntry entry, StorageDirectory destination, string name,
            int limit, CancellationToken token)
        {
            using var source = entry.Open();
            using var file = destination.CreateFile(name).OpenWrite();
            using var hash = SHA256.Create();
            using var output = new CryptoStream(file, hash, CryptoStreamMode.Write, true);
            if (CopyBounded(source, output, limit, token) != entry.Length)
            {
                throw new InvalidDataException("Incomplete chart file.");
            }
            output.FlushFinalBlock();
            return BitConverter.ToString(hash.Hash!).Replace("-", string.Empty).ToLowerInvariant();
        }

        /// <summary>Confirms an earlier download still exists before labeling a row as installed.</summary>
        internal static bool HasLibraryChart(string key)
        {
            if (!LanRoomClient.IsHash(key))
            {
                return false;
            }
            try
            {
                var saved = MajEnv.ChartDirectory.FindDirectory("Online")?.FindDirectory(key);
                return saved != null && saved.FindFile(SongStorage.ChartFileName) != null &&
                    saved.EnumerateEntries().Any(file => !file.IsDirectory && SongStorage.SupportedTrackFileNames.Contains(file.Name));
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return false;
            }
        }
    }
}
