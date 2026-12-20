using Cysharp.Threading.Tasks;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading;
using System.Net.Sockets;
using UnityEngine.Networking;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Bytes received for one ZIP request. A missing total never implies completion.</summary>
    internal readonly record struct ChartDownload(long Received, long Total, double BytesPerSecond, bool Complete = false)
    {
        internal float? Fraction => Complete ? 1f : Total > 0 ? Math.Clamp((float)Received / Total, 0f, 0.999f) : null;
    }

    /// <summary>Calls the Chartroom native room API using a provisioned HTTPS identity.</summary>
    internal sealed class LanRoomClient
    {
        /// <summary>Upper bound for room snapshots and errors.</summary>
        internal const int MaxJsonBytes = 512 * 1024;
        /// <summary>Indicates whether discovery advertised typed rooms and random draws.</summary>
        internal bool RoomTypes { get; private set; }
        /// <summary>The configured server base URL.</summary>
        private readonly Uri _address;
        /// <summary>The address that must appear in the certificate.</summary>
        private readonly IPAddress? _ip;
        /// <summary>Whether discovery reported the cloud socket protocol.</summary>
        internal bool IsCloud { get; private set; }
        /// <summary>The persistent socket for this client's membership.</summary>
        private LanCloudSocket? _socket;
        /// <summary>Reports bytes per second and fractional progress during a package transfer.</summary>
        internal Action<float, double>? UploadProgress { get; set; }
        /// <summary>Reports only ZIP downloads, excluding cover and control requests.</summary>
        internal Action<ChartDownload>? DownloadProgress { get; set; }
        /// <summary>The certificate pinned to this exact server endpoint after a successful first connection.</summary>
        internal string Fingerprint { get; private set; } = string.Empty;

        /// <summary>The normalized server endpoint used to store trust separately for each room server.</summary>
        internal string Authority => _address.GetLeftPart(UriPartial.Authority);

        /// <summary>Creates a client from a server address.</summary>
        /// <param name="address">The HTTPS server address from its client configuration.</param>
        /// <exception cref="ArgumentException">The address is invalid.</exception>
        internal LanRoomClient(string address)
        {
            var endpoint = address.Trim();
            if (!endpoint.Contains("://", StringComparison.Ordinal))
            {
                endpoint = "https://" + endpoint;
            }
            if (!Uri.TryCreate(endpoint, UriKind.Absolute, out var uri) ||
                uri.AbsolutePath != "/" || uri.Query.Length != 0 || uri.Fragment.Length != 0 || uri.UserInfo.Length != 0)
            {
                throw new ArgumentException("Enter the HTTPS server address.");
            }
            IPAddress.TryParse(uri.DnsSafeHost.Trim('[', ']'), out var ip);
            if (uri.Scheme != Uri.UriSchemeHttps &&
                !(uri.Scheme == Uri.UriSchemeHttp && ip is not null && IPAddress.IsLoopback(ip)))
            {
                throw new ArgumentException("Enter an HTTPS server address. HTTP is available only on loopback for local testing.");
            }
            _address = uri;
            _ip = ip;
        }

        /// <summary>Restores the existing pin before any request to the endpoint.</summary>
        /// <param name="fingerprint">The previously trusted certificate digest, or empty for a new server.</param>
        /// <exception cref="ArgumentException">A stored digest is malformed.</exception>
        internal void RestoreTrust(string fingerprint)
        {
            var normalized = fingerprint.Trim().Replace(":", string.Empty).ToLowerInvariant();
            if (normalized.Length != 0 && !IsHash(normalized))
            {
                throw new ArgumentException("The saved room certificate fingerprint is invalid.");
            }
            Fingerprint = _address.Scheme == Uri.UriSchemeHttps && _ip is not null ? normalized : string.Empty;
        }

        /// <summary>Restricts automatic certificate pinning to private IPv4 and emulator loopback.</summary>
        /// <param name="address">The configured IP address.</param>
        /// <returns>Whether first-use pinning can apply to this address.</returns>
        internal static bool IsLocalTrustAddress(IPAddress address)
        {
            if (address.AddressFamily != AddressFamily.InterNetwork)
            {
                return false;
            }
            var octets = address.GetAddressBytes();
            return octets[0] is 10 or 127 || octets[0] == 172 && octets[1] is >= 16 and <= 31 ||
                octets[0] == 192 && octets[1] == 168 || octets[0] == 169 && octets[1] == 254;
        }

        /// <summary>Obtains the room list without sending a player name or member credential on first use.</summary>
        /// <param name="token">Cancels the probe.</param>
        /// <returns>The discoverable room snapshots.</returns>
        /// <exception cref="LanRoomException">The endpoint failed validation or returned no room list.</exception>
        internal async UniTask<JArray> DiscoverAsync(CancellationToken token)
        {
            var bootstrap = _address.Scheme == Uri.UriSchemeHttps && Fingerprint.Length == 0 && _ip is not null && IsLocalTrustAddress(_ip);
            using var certificate = bootstrap ? new RoomCertificate(_ip!, string.Empty) : null;
            var bytes = await SendAsync("/api/rooms", null, null, null, MaxJsonBytes, token, bootstrap: certificate);
            var result = JObject.Parse(Encoding.UTF8.GetString(bytes));
            IsCloud = (string?)result["transport"] == "websocket" && (int?)result["version"] == 1;
            RoomTypes = IsCloud && (bool?)result["roomTypes"] == true;
            if (IsCloud && (Fingerprint.Length != 0 || bootstrap))
            {
                throw new LanRoomException(0, "Use the cloud service's public HTTPS domain for a trusted WebSocket.");
            }
            if (result["rooms"] is not JArray rooms)
            {
                throw new LanRoomException(0, "The server did not return a room list.");
            }
            if (bootstrap)
            {
                Fingerprint = certificate!.ObservedFingerprint ?? throw new LanRoomException(0, "The server certificate could not be verified.");
            }
            return rooms;
        }

        /// <summary>Reads a monotonic local timestamp in milliseconds.</summary>
        internal static double Now => Stopwatch.GetTimestamp() * (1000d / Stopwatch.Frequency);

        /// <summary>Checks an identifier before using it in a path or header.</summary>
        /// <param name="text">The claimed lowercase hash.</param>
        /// <returns>Whether the identifier is a hexadecimal SHA-256 digest.</returns>
        internal static bool IsHash(string text)
        {
            return text.Length == 64 && text.All(ch => ch is >= '0' and <= '9' or >= 'a' and <= 'f');
        }

        /// <summary>Produces the room protocol's lowercase SHA-256 digest.</summary>
        /// <param name="bytes">The original bytes.</param>
        /// <returns>The lowercase digest.</returns>
        internal static string Hash(byte[] bytes)
        {
            using var sha = SHA256.Create();
            return BitConverter.ToString(sha.ComputeHash(bytes)).Replace("-", string.Empty).ToLowerInvariant();
        }

        /// <summary>Invokes a room endpoint and timestamps its JSON response.</summary>
        /// <param name="path">The same-origin API path.</param>
        /// <param name="member">The room member token, when required.</param>
        /// <param name="body">The JSON body, or null for a GET.</param>
        /// <param name="token">Cancels the request.</param>
        /// <param name="package">The ZIP body for an upload, when present.</param>
        /// <param name="difficulty">The uploaded chart's one-based difficulty slot.</param>
        /// <returns>The response and timestamps used for clock synchronization.</returns>
        internal async UniTask<(JObject Json, double Sent, double Received)> JsonAsync(string path, string? member,
            object? body, CancellationToken token, byte[]? package = null, string? difficulty = null,
            string? chartHash = null, string? packageHash = null, int? drawRound = null)
        {
            var sent = Now;
            var content = package ?? (body is null ? null : Encoding.UTF8.GetBytes(JsonConvert.SerializeObject(body)));
            var bytes = await SendAsync(path, member, content, package is null ? "application/json" : "application/zip",
                MaxJsonBytes, token, difficulty: difficulty, hash: packageHash, chartHash: chartHash, drawRound: drawRound);
            var received = Now;
            return (JObject.Parse(Encoding.UTF8.GetString(bytes)), sent, received);
        }

        /// <summary>Executes a cloud room command on the membership's persistent socket.</summary>
        /// <param name="code">The authenticated room code.</param>
        /// <param name="member">The server-issued membership token.</param>
        /// <param name="action">The room action.</param>
        /// <param name="body">An optional command payload.</param>
        /// <param name="token">Cancels the command.</param>
        /// <returns>The acknowledged snapshot and clock sample.</returns>
        internal UniTask<(JObject Json, double Sent, double Received)> SocketAsync(string code, string member,
            string action, object? body, CancellationToken token)
        {
            var endpoint = new UriBuilder(_address) { Path = "/ws/rooms/" + code,
                Scheme = _address.Scheme == Uri.UriSchemeHttps ? "wss" : "ws", Port = _address.Port };
            _socket ??= new LanCloudSocket(endpoint.Uri, member);
            return _socket.ExchangeAsync(action, body, token);
        }

        /// <summary>Consumes the latest room broadcast if one has arrived.</summary>
        /// <returns>The most recent push, or null.</returns>
        internal JObject? TakePush() => _socket?.TakePush();

        /// <summary>Closes the cloud transport when membership ends.</summary>
        internal void Disconnect()
        {
            _socket?.Dispose();
            _socket = null;
        }

        /// <summary>Downloads a room's current ZIP under the matching package identifier.</summary>
        /// <param name="path">The authenticated package endpoint.</param>
        /// <param name="member">The room member token.</param>
        /// <param name="hash">The expected ZIP digest.</param>
        /// <param name="token">Cancels the download.</param>
        /// <returns>The bounded ZIP byte array.</returns>
        internal UniTask<byte[]> PackageAsync(string path, string member, string hash, CancellationToken token)
        {
            return SendAsync(path, member, null, null, LanChartPackage.MaxPackageBytes, token, hash: hash);
        }

        /// <summary>Reads an optional, bounded JPEG or PNG thumbnail from the room.</summary>
        /// <param name="path">The room cover endpoint.</param>
        /// <param name="member">The room member token.</param>
        /// <param name="hash">The expected ZIP digest.</param>
        /// <param name="token">Cancels the transfer.</param>
        /// <returns>The encoded cover.</returns>
        internal UniTask<byte[]> CoverAsync(string path, string member, string hash, CancellationToken token)
        {
            return SendAsync(path, member, null, null, LanChartPackage.MaxCoverBytes, token, hash: hash);
        }

        /// <summary>Sends a bounded, non-redirecting, certificate-pinned request.</summary>
        /// <param name="path">The same-origin path.</param>
        /// <param name="member">The optional membership token.</param>
        /// <param name="body">The body for a POST.</param>
        /// <param name="contentType">The media type of the body.</param>
        /// <param name="limit">The largest accepted response.</param>
        /// <param name="token">Cancels the request.</param>
        /// <param name="difficulty">The optional upload difficulty.</param>
        /// <param name="hash">The optional expected download package digest.</param>
        /// <param name="bootstrap">An optional discovery-only first-use certificate verifier.</param>
        /// <returns>The response body.</returns>
        /// <exception cref="LanRoomException">The server or transport rejected the request.</exception>
        private async UniTask<byte[]> SendAsync(string path, string? member, byte[]? body, string? contentType,
            int limit, CancellationToken token, string? difficulty = null, string? hash = null,
            RoomCertificate? bootstrap = null, string? chartHash = null, int? drawRound = null)
        {
            token.ThrowIfCancellationRequested();
            var download = new BoundedDownload(limit);
            using var certificate = Fingerprint.Length != 0 ? new RoomCertificate(_ip!, Fingerprint) : null;
            var request = new UnityWebRequest(new Uri(_address, path), body is null ? "GET" : "POST", download,
                body is null ? null : new UploadHandlerRaw(body) { contentType = contentType });
            request.certificateHandler = bootstrap ?? certificate;
            request.disposeCertificateHandlerOnDispose = false;
            var chartTransfer = difficulty is not null || limit == LanChartPackage.MaxPackageBytes;
            request.timeout = chartTransfer ? 480 : limit > MaxJsonBytes ? 40 : _address.IsLoopback ? 7 : 20;
            request.redirectLimit = 0;
            request.SetRequestHeader("X-Room-Client", "majdata");
            request.SetRequestHeader("X-Room-Individual-Return", "1");
            if (member is not null)
            {
                request.SetRequestHeader("X-Player", member);
            }
            if (difficulty is not null)
            {
                request.SetRequestHeader("X-Chart-Difficulty", difficulty);
            }
            if (drawRound.HasValue)
            {
                request.SetRequestHeader("X-Draw-Round", drawRound.Value.ToString(System.Globalization.CultureInfo.InvariantCulture));
            }
            if (hash is not null)
            {
                request.SetRequestHeader("X-Chart-Package", hash);
            }
            if (chartHash is not null)
            {
                request.SetRequestHeader("X-Chart-Content", chartHash);
            }
            try
            {
                var operation = request.SendWebRequest();
                var started = Now;
                var progressAt = started;
                var lastProgress = started;
                ulong previousBytes = 0;
                while (!operation.isDone)
                {
                    var now = Now;
                    if (chartTransfer && now >= progressAt)
                    {
                        var sentPackage = difficulty is not null;
                        var bytesTransferred = sentPackage ? request.uploadedBytes : request.downloadedBytes;
                        if (bytesTransferred != previousBytes)
                        {
                            previousBytes = bytesTransferred;
                            lastProgress = now;
                        }
                        if (now - lastProgress >= 40000)
                        {
                            throw new LanRoomException(0, "Chart transfer stalled while waiting for data.");
                        }
                        var elapsed = Math.Max(1d, now - started);
                        var speed = bytesTransferred * 1000d / elapsed;
                        if (sentPackage)
                        {
                            UploadProgress?.Invoke(request.uploadProgress, speed);
                        }
                        else
                        {
                            DownloadProgress?.Invoke(new ChartDownload((long)bytesTransferred, download.ContentLength, speed));
                        }
                        progressAt = now + 200;
                    }
                    await UniTask.Yield(token);
                }
                var bytes = download.Read();
                if (request.result == UnityWebRequest.Result.Success)
                {
                    return bytes;
                }
                var message = request.error ?? "Unable to reach the room server.";
                if (request.responseCode >= 400)
                {
                    try
                    {
                        message = (string?)JObject.Parse(Encoding.UTF8.GetString(bytes))["error"] ?? message;
                    }
                    catch (JsonException)
                    {
                    }
                }
                throw new LanRoomException(request.responseCode, message);
            }
            finally
            {
                if (!request.isDone)
                {
                    request.Abort();
                }
                request.Dispose();
                download.Release();
            }
        }

        /// <summary>Stops receiving as soon as a response exceeds its protocol limit.</summary>
        private sealed class BoundedDownload : DownloadHandlerScript
        {
            /// <summary>The configured byte limit.</summary>
            private readonly int _limit;
            /// <summary>The bytes received so far.</summary>
            private readonly MemoryStream _buffer = new();

            /// <summary>Creates a receiver with a fixed reusable native transfer buffer.</summary>
            /// <param name="limit">The accepted byte count.</param>
            internal BoundedDownload(int limit) : base(new byte[32 * 1024])
            {
                _limit = limit;
            }

            internal long ContentLength { get; private set; }

            protected override void ReceiveContentLengthHeader(ulong length)
            {
                ContentLength = length <= (ulong)_limit ? (long)length : 0;
            }

            protected override bool ReceiveData(byte[] data, int dataLength)
            {
                if (dataLength == 0)
                {
                    return true;
                }
                if (dataLength > _limit - _buffer.Length)
                {
                    return false;
                }
                _buffer.Write(data, 0, dataLength);
                return true;
            }

            /// <summary>Copies the completed response.</summary>
            /// <returns>The received bytes.</returns>
            internal byte[] Read()
            {
                return _buffer.ToArray();
            }

            /// <summary>Releases the managed stream after disposing the Unity request.</summary>
            internal void Release()
            {
                _buffer.Dispose();
            }
        }

        /// <summary>Authenticates the configured server's exact certificate and IP SAN.</summary>
        private sealed class RoomCertificate : CertificateHandler
        {
            /// <summary>The required IP address encoded as network-order bytes.</summary>
            private readonly byte[] _address;
            /// <summary>The required leaf fingerprint.</summary>
            private readonly string _fingerprint;

            /// <summary>The leaf validated for this probe, if TLS provided a valid certificate.</summary>
            internal string? ObservedFingerprint { get; private set; }

            /// <summary>Constructs validation for one room server.</summary>
            /// <param name="address">The configured server IP address.</param>
            /// <param name="fingerprint">The configured certificate digest.</param>
            internal RoomCertificate(IPAddress address, string fingerprint)
            {
                _address = address.GetAddressBytes();
                _fingerprint = fingerprint;
            }

            protected override bool ValidateCertificate(byte[] certificateData)
            {
                var hash = Hash(certificateData);
                if (_fingerprint.Length != 0 && hash != _fingerprint ||
                    ObservedFingerprint is not null && hash != ObservedFingerprint)
                {
                    return false;
                }
                try
                {
                    using var certificate = new X509Certificate2(certificateData);
                    var now = DateTime.UtcNow;
                    var san = certificate.Extensions["2.5.29.17"];
                    if (now < certificate.NotBefore.ToUniversalTime() || now > certificate.NotAfter.ToUniversalTime() ||
                        san is null || !ContainsIp(san.RawData, _address))
                    {
                        return false;
                    }
                    ObservedFingerprint = hash;
                    return true;
                }
                catch (CryptographicException)
                {
                    return false;
                }
            }
        }

        /// <summary>Matches a binary IP address in a DER-encoded Subject Alternative Name extension.</summary>
        /// <param name="san">The raw SAN sequence.</param>
        /// <param name="address">The expected IPv4 or IPv6 bytes.</param>
        /// <returns>Whether the certificate contains that exact IP.</returns>
        internal static bool ContainsIp(ReadOnlySpan<byte> san, ReadOnlySpan<byte> address)
        {
            if (!TryReadDer(ref san, out var sequenceTag, out var entries) || sequenceTag != 0x30 || !san.IsEmpty)
            {
                return false;
            }
            var matched = false;
            while (!entries.IsEmpty)
            {
                if (!TryReadDer(ref entries, out var tag, out var value))
                {
                    return false;
                }
                matched |= tag == 0x87 && value.SequenceEqual(address);
            }
            return matched;
        }

        /// <summary>Consumes a bounded DER value, rejecting invalid or truncated lengths.</summary>
        /// <param name="source">The remaining DER bytes, advanced on success.</param>
        /// <param name="tag">The value's tag.</param>
        /// <param name="value">The value's content bytes.</param>
        /// <returns>Whether a complete value could be consumed.</returns>
        private static bool TryReadDer(ref ReadOnlySpan<byte> source, out byte tag, out ReadOnlySpan<byte> value)
        {
            tag = 0;
            value = default;
            if (source.Length < 2)
            {
                return false;
            }
            tag = source[0];
            var length = (int)source[1];
            var offset = 2;
            if (length >= 128)
            {
                var lengthBytes = length & 127;
                if (lengthBytes is 0 or > 3 || source.Length < offset + lengthBytes)
                {
                    return false;
                }
                length = 0;
                for (var i = 0; i < lengthBytes; i++)
                {
                    length = (length << 8) | source[offset++];
                }
            }
            if (length > source.Length - offset)
            {
                return false;
            }
            value = source.Slice(offset, length);
            source = source[(offset + length)..];
            return true;
        }
    }

    /// <summary>A room request failure carrying the server's status for recovery.</summary>
    internal sealed class LanRoomException : Exception
    {
        /// <summary>The HTTP status, or zero for a transport failure.</summary>
        internal long Status { get; }

        /// <summary>Creates a room request failure.</summary>
        /// <param name="status">The HTTP status, or zero for a transport failure.</param>
        /// <param name="message">The server's error or transport message.</param>
        internal LanRoomException(long status, string message) : base(message)
        {
            Status = status;
        }
    }
}
