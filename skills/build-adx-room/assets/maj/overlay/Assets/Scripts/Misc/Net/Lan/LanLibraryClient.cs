using MajdataPlay.Net.Curl;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using SkiaSharp;
using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Session for one library origin. Does not share cookies, credentials or trust settings with rooms.</summary>
    internal sealed class LanLibraryClient
    {
        private const string Charts = "/api/library/charts";
        internal const int PageSize = 4;
        private readonly Uri _origin;
        private readonly bool _preset;
        internal const string Mirror = "https://mirror.example.org";
        internal const string Edge = "https://edge.example.org";
        private const string ArchivePath = "/api/library/archive";
        private string? _token;

        /// <summary>Only initialization of the HTTP transport touches the platform networking library.</summary>
        private static class Http
        {
            internal static readonly HttpClient Transport = new HttpClient(new CurlHttpMessageHandler
            {
                AllowAutoRedirect = false,
                CookieContainer = null,
                ConnectTimeout = TimeSpan.FromSeconds(12),
                LowSpeedLimit = 1,
                LowSpeedTimeout = TimeSpan.FromSeconds(35),
                AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate
            }) { Timeout = Timeout.InfiniteTimeSpan };
        }

        /// <summary>Gets the normalized HTTPS origin or the explicit local development loopback.</summary>
        internal string Origin => _origin.GetLeftPart(UriPartial.Authority);

        /// <summary>Gets the signed-in account profile without the bearer token.</summary>
        internal JObject? Account { get; private set; }

        /// <summary>Gets whether the caller has a valid in-memory identity.</summary>
        internal bool SignedIn => _token != null && Account != null;

        internal string PlayerName
        {
            get
            {
                var value = (string?)Account?["displayName"];
                if (string.IsNullOrWhiteSpace(value)) value = (string?)Account?["username"] ?? "";
                return value.Length <= 18 ? value : value.Substring(0, char.IsHighSurrogate(value[17]) ? 17 : 18);
            }
        }

        internal async Task RenameAsync(string name, CancellationToken ct)
        {
            var token = _token;
            var result = await JsonAsync("/api/accounts/display-name", new JObject { ["displayName"] = name }, true, ct);
            ct.ThrowIfCancellationRequested();
            if (token == null || token != _token || result["account"] is not JObject account ||
                (string?)account["username"] != (string?)Account?["username"] || string.IsNullOrWhiteSpace((string?)account["displayName"]))
                throw new InvalidDataException();
            Account = account;
        }

        /// <summary>Checks directory access independently from download permission.</summary>
        internal bool CanBrowse => SignedIn && (string?)Account?["status"] == "active" &&
            ((bool?)Account?["download"] == true || (bool?)Account?["upload"] == true);

        /// <summary>Checks whether the server granted the signed-in account download rights.</summary>
        internal bool CanDownload => CanBrowse && (bool?)Account?["download"] == true;

        /// <summary>Creates an isolated session, using exactly the server selected in the room dialog.</summary>
        /// <param name="address">Server authority with optional HTTPS scheme.</param>
        internal LanLibraryClient(string address, string? primary = null, string? cloud = null)
        {
            _origin = new Uri(new LanRoomClient(address).Authority);
            _preset = Origin == primary || Origin == cloud;
        }

        /// <summary>Removes all credentials from this object.</summary>
        internal void Clear()
        {
            _token = null;
            Account = null;
        }

        /// <summary>Validates the server's password length limits before making a request.</summary>
        /// <param name="value">Candidate password, never trimmed or normalized.</param>
        internal static bool ValidPassword(string value) => value.Length >= 10 && Encoding.UTF8.GetByteCount(value) <= 256;

        /// <summary>Registers a new account; the server retains its approval policy.</summary>
        internal Task<JObject> RegisterAsync(string user, string password, CancellationToken ct) =>
            JsonAsync("/api/accounts/register", new JObject { ["username"] = user, ["password"] = password }, false, ct);

        /// <summary>Saves only the server session in memory after a successful login.</summary>
        internal async Task LoginAsync(string user, string password, CancellationToken ct)
        {
            var response = await JsonAsync("/api/accounts/login", new JObject
                { ["username"] = user, ["password"] = password }, false, ct);
            ct.ThrowIfCancellationRequested();
            var token = (string?)response["token"];
            if (token == null || !LanRoomClient.IsHash(token) || response["account"] is not JObject account ||
                string.IsNullOrWhiteSpace((string?)account["username"]))
            {
                throw new InvalidDataException();
            }
            _token = token;
            Account = account;
        }

        /// <summary>Refreshes pending approvals and permissions without accepting ambient cookies.</summary>
        internal async Task RefreshAsync(CancellationToken ct)
        {
            var result = await JsonAsync("/api/accounts/me", null, true, ct);
            ct.ThrowIfCancellationRequested();
            if (result["account"] is not JObject account || (string?)account["username"] != (string?)Account?["username"])
            {
                Clear();
                throw new LanRoomException(401, "Session expired.");
            }
            Account = account;
        }

        /// <summary>Changes only the current account's password. The gateway revokes every previous session.</summary>
        internal async Task ChangePasswordAsync(string current, string replacement, CancellationToken ct)
        {
            var response = await JsonAsync("/api/accounts/change-password", new JObject
                { ["currentPassword"] = current, ["newPassword"] = replacement }, true, ct);
            if ((bool?)response["ok"] != true)
            {
                throw new InvalidDataException();
            }
            Clear();
        }

        /// <summary>Always ends the local session even when the gateway is unavailable.</summary>
        internal async Task LogoutAsync(CancellationToken ct)
        {
            try
            {
                await JsonAsync("/api/accounts/logout", new JObject(), true, ct);
            }
            finally
            {
                Clear();
            }
        }

        /// <summary>Encodes the literal plus sign in displayed levels and keeps PC and server offsets independent.</summary>
        internal static string CatalogPath(string query, string level, int page, string source)
        {
            if (page < 0 || page > int.MaxValue / PageSize || source is not ("pc" or "server" or "all"))
            {
                throw new ArgumentOutOfRangeException();
            }
            return Charts + "?source=" + source + "&limit=" + PageSize + "&offset=" + page * PageSize +
                "&q=" + Uri.EscapeDataString(query.Trim()) + "&level=" + Uri.EscapeDataString(level.Trim());
        }

        /// <summary>Retrieves a small page without synchronizing the entire library.</summary>
        internal Task<JObject> SearchAsync(string query, string level, int page, string source, CancellationToken ct) =>
            JsonAsync(CatalogPath(query, level, page, source), null, true, ct);

        /// <summary>New gateways page after deduplication. Legacy groups remain accessible on one set of controls.</summary>
        internal async Task<JObject> PageAsync(string query, string level, int page, CancellationToken ct)
        {
            var result = await SearchAsync(query, level, page, "all", ct);
            if (result["sources"] is not JArray sources) throw new InvalidDataException();
            var groups = sources.OfType<JObject>()
                .Where(g => (bool?)g["online"] == true && ((string?)g["source"] is "pc" or "server"))
                .OrderByDescending(g => (string?)g["source"] == "server").Take(2).ToArray();
            var entries = new JArray();
            var skip = page * PageSize;
            foreach (var group in groups)
            {
                var count = Math.Max(0, (int?)group["total"] ?? 0);
                var source = (string)group["source"]!;
                if (skip >= count)
                {
                    skip -= count;
                    continue;
                }
                // A legacy page may span two old per-source boundaries.
                for (var part = 0; part < 2 && skip < count && entries.Count < PageSize; part++)
                {
                    var groupPage = skip / PageSize;
                    var data = group;
                    if (groupPage != page)
                    {
                        var response = await SearchAsync(query, level, groupPage, source, ct);
                        data = (response["sources"] as JArray)?.OfType<JObject>()
                            .FirstOrDefault(g => (string?)g["source"] == source) ?? throw new InvalidDataException();
                    }
                    if (data["items"] is not JArray songs) break;
                    foreach (var song in songs.OfType<JObject>().Skip(skip % PageSize).Take(PageSize - entries.Count))
                    {
                        song["source"] = source;
                        entries.Add(song);
                    }
                    skip = (groupPage + 1) * PageSize;
                }
                skip = 0;
                if (entries.Count >= PageSize) break;
            }
            return new JObject { ["items"] = entries, ["online"] = groups.Length > 0,
                ["total"] = groups.Sum(g => Math.Max(0, (int?)g["total"] ?? 0)),
                ["scanning"] = groups.Any(g => (bool?)g["scanning"] == true) };
        }

        /// <summary>Obtains only the playable file metadata before requesting a ZIP or a signed link.</summary>
        internal async Task<LanChartPackage.LibraryPair?> IdentityAsync(string source, string id, CancellationToken ct)
        {
            try
            {
                var meta = await JsonAsync(ItemPath(source, id, "identity"), null, true, ct);
                var chart = (string?)meta["chartSha256"] ?? "";
                var music = (string?)meta["musicSha256"] ?? "";
                var textSize = (long?)meta["chartBytes"] ?? 0;
                var musicSize = (long?)meta["musicBytes"] ?? 0;
                if ((string?)meta["id"] != id || (string?)meta["source"] != source ||
                    !LanRoomClient.IsHash(chart) || !LanRoomClient.IsHash(music) ||
                    textSize is <= 0 or > 262144 || musicSize is <= 0 or > LanChartPackage.MaxPackageBytes)
                {
                    throw new InvalidDataException();
                }
                return new LanChartPackage.LibraryPair(chart, music, textSize, musicSize);
            }
            catch (LanRoomException error) when (error.Status is 404 or 405)
            {
                // A self-hosted v1 server still supports direct download with install-time validation.
                return null;
            }
        }

        /// <summary>Builds a relative path only from a validated chart identifier and source.</summary>
        internal static string ItemPath(string source, string id, string operation)
        {
            if (!LanRoomClient.IsHash(id) || source is not ("pc" or "server") ||
                operation is not ("download" or "thumbnail" or "transfer" or "identity"))
            {
                throw new InvalidDataException();
            }
            return Charts + "/" + id + "/" + operation + "?source=" + source;
        }

        /// <summary>Gets a thumbnail without downloading the chart. Each decode has an independent size cap.</summary>
        internal async Task<byte[]?> CoverAsync(string source, string id, CancellationToken ct)
        {
            var path = ItemPath(source, id, "thumbnail");
            var data = await RequestAsync(new Uri(_origin, path), null, true, 512 * 1024, null, ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            using var buffer = SKData.CreateCopy(data);
            using var codec = SKCodec.Create(buffer);
            if (codec == null || codec.Info.Width is <= 0 or > 512 || codec.Info.Height is <= 0 or > 512)
            {
                return null;
            }
            using var bitmap = SKBitmap.Decode(codec);
            if (bitmap == null)
            {
                return null;
            }
            using var jpeg = bitmap.Encode(SKEncodedImageFormat.Jpeg, 82);
            return jpeg?.ToArray();
        }

        /// <summary>Limits optional signed downloads to the configured Shanghai object storage provider.</summary>
        internal static bool IsStorageUrl(Uri url) => url.IsAbsoluteUri && url.Scheme == Uri.UriSchemeHttps &&
            url.Port == 443 && url.UserInfo.Length == 0 && url.Fragment.Length == 0 &&
            url.IdnHost.EndsWith(".oss-cn-shanghai.aliyuncs.com", StringComparison.OrdinalIgnoreCase) &&
            url.Query.Length > 1;

        /// <summary>Only the two preconfigured services can issue tickets to the fixed ZIP endpoints.</summary>
        internal static bool IsArchiveUrl(string mode, Uri url) =>
            url.IsAbsoluteUri && url.Scheme == Uri.UriSchemeHttps && url.UserInfo.Length == 0 &&
            url.Query.Length == 0 && url.Fragment.Length == 0 && url.Port == 443 &&
            ((mode == "mirror" && url.OriginalString == Mirror + ArchivePath) ||
             (mode == "cloudflare" && url.OriginalString == Edge + ArchivePath));

        private async Task<JObject?> TicketAsync(string path, CancellationToken ct)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                return await JsonAsync(path, null, true, ct);
            }
            catch (LanRoomException error) when (error.Status is 401 or 403 or 429)
            {
                throw;
            }
            catch (Exception error) when (!ct.IsCancellationRequested && error is not OutOfMemoryException)
            {
                return null;
            }
        }

        private async Task ReceiptAsync(JObject ticket, string route, CancellationToken ct, string? outcome = null, long elapsed = 0)
        {
            if (!Guid.TryParseExact((string?)ticket["receipt"], "D", out var receipt)) return;
            using var brief = CancellationTokenSource.CreateLinkedTokenSource(ct);
            brief.CancelAfter(outcome == null || outcome == "ok" ? 3000 : 1500);
            var path = Charts + "/download-receipt/" + receipt.ToString("D") +
                (outcome != null ? "?route=" + route + "&result=" + outcome + "&ms=" + Math.Min(600000L, elapsed) :
                    route == "oss" ? "" : "?route=" + route);
            try
            {
                await JsonAsync(path, new JObject(), true, brief.Token);
            }
            catch (Exception error) when (error is not OutOfMemoryException)
            {
                // The archive is already verified. A missing acknowledgement never triggers a retry.
            }
        }

        // Only known route identifiers affect the request. Never send a bearer to a ticket URL.
        internal static JObject[] OrderedRoutes(JObject plan)
        {
            if ((int?)plan["version"] != 2 || !Guid.TryParseExact((string?)plan["receipt"], "D", out _) ||
                plan["routes"] is not JArray array || array.Count > 4) throw new InvalidDataException("Bad route plan.");
            var seen = new System.Collections.Generic.HashSet<string>(StringComparer.Ordinal);
            return array.OfType<JObject>().Where(row =>
            {
                var mode = (string?)row["mode"] ?? "";
                return (mode is "mirror" or "cloudflare" or "oss" or "gateway") && seen.Add(mode);
            }).ToArray();
        }

        private async Task<byte[]> DownloadOrderedAsync(JObject plan, string path, string source, string id,
            long expected, IProgress<ChartDownload> progress, CancellationToken ct)
        {
            var routes = OrderedRoutes(plan);
            var size = (long?)plan["bytes"] ?? 0;
            var digest = (string?)plan["sha256"];
            var nonce = Guid.ParseExact((string)plan["receipt"]!, "D").ToString("D");
            if (size is <= 0 or > LanChartPackage.MaxPackageBytes || (expected != 0 && size != expected) ||
                (!string.IsNullOrEmpty(digest) && !LanRoomClient.IsHash(digest))) throw new InvalidDataException("Stale catalog entry.");
            foreach (var target in routes)
            {
                ct.ThrowIfCancellationRequested();
                var mode = (string)target["mode"]!;
                var clock = Stopwatch.StartNew();
                try
                {
                    Uri url;
                    string? grant = null;
                    bool origin = mode == "gateway";
                    if (origin)
                    {
                        url = new Uri(_origin, ItemPath(source, id, "download") + "&receipt=" + nonce);
                    }
                    else if (mode == "oss")
                    {
                        var entry = await TicketAsync(path + "&route=oss&receipt=" + nonce, ct);
                        if ((string?)entry?["mode"] == "miss") continue;
                        if (entry == null || (string?)entry["mode"] != "oss" || (long?)entry["bytes"] != size ||
                            (string?)entry["receipt"] != nonce || (!string.IsNullOrEmpty(digest) && (string?)entry["sha256"] != digest) ||
                            !Uri.TryCreate((string?)entry["url"], UriKind.Absolute, out url) || !IsStorageUrl(url))
                            throw new IOException("Object route unavailable.");
                    }
                    else
                    {
                        grant = (string?)target["grant"];
                        if (!_preset || string.IsNullOrEmpty(digest) ||
                            !Uri.TryCreate((string?)target["url"], UriKind.Absolute, out url) || !IsArchiveUrl(mode, url) ||
                            grant == null || grant.Length > 320 || !grant.StartsWith("v1.", StringComparison.Ordinal)) continue;
                    }
                    var bytes = await RequestAsync(url, null, origin, (int)size, progress, ct, grant, origin ? null : mode)
                        .ConfigureAwait(false);
                    ct.ThrowIfCancellationRequested();
                    if (bytes.LongLength != size || !IsArchive(bytes) ||
                        (!string.IsNullOrEmpty(digest) && LanRoomClient.Hash(bytes) != digest)) throw new InvalidDataException();
                    await ReceiptAsync(plan, mode, ct, "ok", clock.ElapsedMilliseconds);
                    ct.ThrowIfCancellationRequested();
                    return bytes;
                }
                catch (LanRoomException error) when (error.Status is 401 or 403 or 429) { throw; }
                catch (Exception error) when (!ct.IsCancellationRequested && error is not OutOfMemoryException)
                {
                    string result = RouteResult(error);
                    await ReceiptAsync(plan, mode, ct, result, clock.ElapsedMilliseconds);
                }
            }
            ct.ThrowIfCancellationRequested();
            throw new LanRoomException(503, "No available download route.");
        }

        // A newly added chart may not yet exist on a replica. Only the library can reject a login.
        internal static Exception ObjectError(HttpStatusCode status) =>
            status == HttpStatusCode.NotFound ? new LanRoomException(404, "Archive not found.") :
                new HttpRequestException("Object storage unavailable.");

        internal static string RouteResult(Exception error) => error switch
        {
            LanRoomException { Status: 404 } => "missing",
            TimeoutException => "timeout",
            InvalidDataException => "integrity",
            _ => "network"
        };

        /// <summary>Use the exact server sequence, or the original fallback chain on a pre-v2 server.</summary>
        internal async Task<byte[]> DownloadAsync(string source, string id, long expected, IProgress<ChartDownload> progress,
            CancellationToken ct)
        {
            if (!CanDownload) throw new LanRoomException(403, "Download not approved.");
            if (expected is < 0 or > LanChartPackage.MaxPackageBytes) throw new InvalidDataException();
            var path = ItemPath(source, id, "transfer");
            var ticket = await TicketAsync(path + "&route=auto&plan=2", ct);
            if ((string?)ticket?["mode"] == "ordered")
                return await DownloadOrderedAsync(ticket!, path, source, id, expected, progress, ct);
            var digest = (string?)ticket?["sha256"];
            foreach (var mode in new[] { "mirror", "cloudflare", "oss" })
            {
                ct.ThrowIfCancellationRequested();
                var oss = mode == "oss";
                if (oss && (ticket == null || (string?)ticket["mode"] == "routes"))
                {
                    ticket = await TicketAsync(path, ct);
                }
                if (ticket == null || (!oss && !_preset)) continue;
                try
                {
                    var route = oss ? ticket : (ticket["routes"] as JArray)?.OfType<JObject>().Take(4)
                        .FirstOrDefault(r => (string?)r["mode"] == mode);
                    var size = (long?)ticket["bytes"] ?? 0;
                    if (route == null || (string?)route["mode"] != mode || size is <= 0 or > LanChartPackage.MaxPackageBytes ||
                        (expected != 0 && size != expected) || !Uri.TryCreate((string?)route["url"], UriKind.Absolute, out var url))
                    {
                        continue;
                    }
                    var grant = oss ? null : (string?)route["grant"];
                    digest ??= (string?)ticket["sha256"];
                    if (oss ? !IsStorageUrl(url) : !IsArchiveUrl(mode, url) ||
                        !LanRoomClient.IsHash(digest ?? "") || grant == null || grant.Length > 320 ||
                        !grant.StartsWith("v1.", StringComparison.Ordinal)) continue;
                    var bytes = await RequestAsync(url, null, false, (int)size, progress, ct, grant, mode).ConfigureAwait(false);
                    ct.ThrowIfCancellationRequested();
                    if (bytes.LongLength != size || !IsArchive(bytes) ||
                        (!string.IsNullOrEmpty(digest) && LanRoomClient.Hash(bytes) != digest)) continue;
                    await ReceiptAsync(ticket, mode, ct);
                    ct.ThrowIfCancellationRequested();
                    return bytes;
                }
                catch (Exception error) when (!ct.IsCancellationRequested && error is not OutOfMemoryException)
                {
                    // A stale mirror grant is isolated from the account session.
                }
            }
            ct.ThrowIfCancellationRequested();
            var direct = new Uri(_origin, ItemPath(source, id, "download"));
            var result = await RequestAsync(direct, null, true, LanChartPackage.MaxPackageBytes, progress, ct);
            if (!IsArchive(result) || (expected > 0 && result.LongLength != expected) ||
                (!string.IsNullOrEmpty(digest) && LanRoomClient.Hash(result) != digest))
            {
                throw new InvalidDataException();
            }
            return result;
        }
        private static bool IsArchive(byte[] value) => value.Length >= 4 && value[0] == 80 && value[1] == 75 &&
            value[2] == 3 && value[3] == 4;

        /// <summary>Uses the expected origin for every account or directory operation.</summary>
        private async Task<JObject> JsonAsync(string path, JObject? body, bool authenticated, CancellationToken ct)
        {
            var result = await RequestAsync(new Uri(_origin, path), body, authenticated, LanRoomClient.MaxJsonBytes, null, ct);
            ct.ThrowIfCancellationRequested();
            return JObject.Parse(Encoding.UTF8.GetString(result));
        }

        /// <summary>Bounds received bytes even if no Content-Length is supplied. Never returns server text in an exception.</summary>
        private async Task<byte[]> RequestAsync(Uri destination, JObject? body, bool authenticated, int max,
            IProgress<ChartDownload>? progress, CancellationToken ct, string? grant = null, string? route = null)
        {
            var local = string.Equals(destination.GetLeftPart(UriPartial.Authority), Origin, StringComparison.OrdinalIgnoreCase);
            if (route != null ? authenticated || body != null || (route == "oss" ?
                    grant != null || !IsStorageUrl(destination) :
                    !_preset || grant == null || !IsArchiveUrl(route, destination)) : !local)
            {
                throw new InvalidOperationException();
            }
            using var timer = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timer.CancelAfter(route != null ? 9500 : progress == null ? 18000 : 25000);
            var token = timer.Token;
            using var request = new HttpRequestMessage(body == null && grant == null ? HttpMethod.Get : HttpMethod.Post, destination);
            if (authenticated)
            {
                request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", _token ?? throw new LanRoomException(401, "Login required."));
            }
            if (body != null)
            {
                request.Content = new StringContent(body.ToString(Formatting.None), Encoding.UTF8, "application/json");
            }
            if (grant != null) request.Content = new StringContent(grant, Encoding.ASCII, "text/plain");
            try
            {
                using var result = await Http.Transport.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false);
                if (!result.IsSuccessStatusCode || route != null && result.StatusCode != HttpStatusCode.OK)
                {
                    if (route != null)
                    {
                        throw ObjectError(result.StatusCode);
                    }
                    throw new LanRoomException((int)result.StatusCode, "Library request failed.");
                }
                var total = result.Content.Headers.ContentLength.GetValueOrDefault();
                if (total > max)
                {
                    throw new InvalidDataException();
                }
                using var stream = await result.Content.ReadAsStreamAsync().ConfigureAwait(false);
                using var output = new MemoryStream(total > 0 ? (int)total : 4096);
                var buffer = new byte[32768];
                var clock = Stopwatch.StartNew();
                long update = 0;
                while (true)
                {
                    if (route != null || progress != null) timer.CancelAfter(route != null ? 15000 : 25000);
                    var length = await stream.ReadAsync(buffer, 0, buffer.Length, token).ConfigureAwait(false);
                    if (length == 0)
                    {
                        break;
                    }
                    if (length > max - output.Length)
                    {
                        throw new InvalidDataException();
                    }
                    output.Write(buffer, 0, length);
                    if (progress != null && clock.ElapsedMilliseconds >= update)
                    {
                        progress.Report(new ChartDownload(output.Length, total, output.Length / Math.Max(0.01d, clock.Elapsed.TotalSeconds)));
                        update = clock.ElapsedMilliseconds + 180;
                    }
                }
                token.ThrowIfCancellationRequested();
                return output.ToArray();
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                throw new TimeoutException();
            }
        }
    }
}
