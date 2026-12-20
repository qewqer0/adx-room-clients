using Cysharp.Threading.Tasks;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using System;
using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Maintains one authenticated WebSocket and coalesces unsolicited snapshots.</summary>
    internal sealed class LanCloudSocket : IDisposable
    {
        /// <summary>The room endpoint and credentials used to reestablish a dropped connection.</summary>
        private readonly Uri _endpoint;
        private readonly string _credential;
        /// <summary>Protects the one in-flight request and the latest server push.</summary>
        private readonly object _gate = new();
        private ClientWebSocket? _socket;
        private TaskCompletionSource<JObject>? _reply;
        private JObject? _push;
        private long _requestId;
        private bool _disposed;

        /// <summary>Creates a disconnected transport for a single room.</summary>
        /// <param name="endpoint">The same-origin WebSocket URL.</param>
        /// <param name="credential">The room's session token.</param>
        internal LanCloudSocket(Uri endpoint, string credential)
        {
            _endpoint = endpoint;
            _credential = credential;
        }

        /// <summary>Consumes only the latest unsolicited snapshot to bound memory across frames.</summary>
        /// <returns>The latest snapshot, when available.</returns>
        internal JObject? TakePush()
        {
            lock (_gate)
            {
                var result = _push;
                _push = null;
                return result;
            }
        }

        /// <summary>Sends a serialized command with a bounded connect and response deadline.</summary>
        /// <param name="action">The protocol command.</param>
        /// <param name="body">The optional JSON payload.</param>
        /// <param name="token">Cancels the action with the membership.</param>
        /// <returns>The acknowledged room snapshot.</returns>
        internal async UniTask<(JObject Json, double Sent, double Received)> ExchangeAsync(
            string action, object? body, CancellationToken token)
        {
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(TimeSpan.FromSeconds(8));
            var completion = new TaskCompletionSource<JObject>(TaskCreationOptions.RunContinuationsAsynchronously);
            var id = ++_requestId;
            var sent = 0d;
            var received = 0d;
            JObject result;
            try
            {
                var socket = await ConnectAsync(deadline.Token);
                using var registration = deadline.Token.Register(() => completion.TrySetCanceled());
                lock (_gate)
                {
                    _reply = completion;
                }
                var message = new JObject { ["id"] = id, ["action"] = action, ["scoreDelta"] = 1, ["lobbyPulse"] = 2 };
                if (body is JObject payload)
                {
                    message["body"] = payload;
                }
                var bytes = Encoding.UTF8.GetBytes(message.ToString(Formatting.None));
                sent = LanRoomClient.Now;
                await socket.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, deadline.Token);
                result = await completion.Task;
                received = LanRoomClient.Now;
            }
            catch (Exception error) when (error is WebSocketException or OperationCanceledException or IOException)
            {
                CloseSocket();
                token.ThrowIfCancellationRequested();
                throw new LanRoomException(0, "Cloud room connection interrupted. Reconnecting.");
            }
            finally
            {
                lock (_gate)
                {
                    if (_reply == completion)
                    {
                        _reply = null;
                    }
                }
            }
            if (result["error"] is JValue errorValue)
            {
                throw new LanRoomException((long?)result["status"] ?? 0, (string?)errorValue ?? "Room command failed.");
            }
            return ((JObject)result["room"]!, sent, received);
        }

        /// <summary>Connects the socket on demand and starts the single background receiver.</summary>
        /// <param name="token">The dial deadline.</param>
        /// <returns>The connected WebSocket.</returns>
        private async Task<ClientWebSocket> ConnectAsync(CancellationToken token)
        {
            if (_disposed)
            {
                throw new OperationCanceledException();
            }
            if (_socket is { State: WebSocketState.Open } current)
            {
                return current;
            }
            CloseSocket();
            var socket = new ClientWebSocket();
            _socket = socket;
            socket.Options.SetRequestHeader("X-Player", _credential);
            await socket.ConnectAsync(_endpoint, token).ConfigureAwait(false);
            _ = ReceiveAsync(socket);
            return socket;
        }

        private static readonly string[] ScoreFields = { "achievement", "dxScore", "maxDxScore", "combo", "maxCombo",
            "critical", "perfect", "great", "good", "miss", "fast", "late", "progressMs", "fc", "ap" };

        /// <summary>Applies a frame only to the most recent baseline from this particular connection.</summary>
        internal static JObject LiveRoom(JObject? previous, JArray frame)
        {
            var phase = (string?)previous?["phase"];
            var pulse = frame.Count == 3 && phase is "lobby" or "drawing" or "loading" or "scheduled" or "results";
            if (previous == null || (phase != "playing" && !pulse) ||
                (frame.Count != 3 && frame.Count != 4 + ScoreFields.Length) ||
                frame[0].Type != JTokenType.Integer || frame[1].Type != JTokenType.Integer || frame[2].Type != JTokenType.Integer ||
                (long?)frame[0] != (long?)previous["round"] || (long?)frame[1] <= (long?)previous["snapshot"])
            {
                throw new InvalidDataException("Missing current score baseline.");
            }
            // The UI may still hold the previous object. Never edit it on the socket thread.
            var next = (JObject)previous.DeepClone();
            next["snapshot"] = frame[1];
            next["serverNow"] = frame[2];
            if (frame.Count == 3) return next;
            if (next["players"] is not JArray players || frame[3].Type != JTokenType.String)
                throw new InvalidDataException("Invalid player list.");
            foreach (var player in players)
            {
                if ((string?)player["id"] != (string?)frame[3]) continue;
                var score = new JObject();
                for (var i = 0; i < ScoreFields.Length; ++i)
                    score[ScoreFields[i]] = frame[i + 4];
                player["gameScore"] = score;
                return next;
            }
            throw new InvalidDataException("Unknown score owner.");
        }

        /// <summary>Reads size-bounded complete JSON messages and routes acknowledgements or pushes.</summary>
        /// <param name="socket">The established socket.</param>
        /// <returns>The receive pump's lifetime.</returns>
        private async Task ReceiveAsync(ClientWebSocket socket)
        {
            var buffer = new byte[8192];
            JObject? baseline = null;
            using var message = new MemoryStream();
            try
            {
                while (socket.State == WebSocketState.Open)
                {
                    var chunk = await socket.ReceiveAsync(new ArraySegment<byte>(buffer), CancellationToken.None).ConfigureAwait(false);
                    if (chunk.MessageType == WebSocketMessageType.Close)
                    {
                        break;
                    }
                    if (chunk.MessageType != WebSocketMessageType.Text || message.Length + chunk.Count > LanRoomClient.MaxJsonBytes)
                    {
                        throw new InvalidDataException("Invalid cloud room message.");
                    }
                    message.Write(buffer, 0, chunk.Count);
                    if (!chunk.EndOfMessage)
                    {
                        continue;
                    }
                    var json = JObject.Parse(Encoding.UTF8.GetString(message.GetBuffer(), 0, (int)message.Length));
                    message.SetLength(0);
                    if (json["delta"] is JArray delta)
                    {
                        json["room"] = LiveRoom(baseline, delta);
                    }
                    if (json["room"] is JObject next)
                    {
                        baseline = next;
                    }
                    lock (_gate)
                    {
                        if (_socket != socket)
                        {
                            break;
                        }
                        if ((long?)json["id"] == _requestId)
                        {
                            _reply?.TrySetResult(json);
                        }
                        else if (json["id"] is null && json["room"] is JObject room)
                        {
                            _push = room;
                        }
                    }
                }
            }
            catch (Exception error) when (error is WebSocketException or ObjectDisposedException or
                InvalidDataException or JsonException or OperationCanceledException or IOException)
            {
                // The next command reconnects from the latest known room membership.
            }
            finally
            {
                lock (_gate)
                {
                    if (_socket == socket)
                    {
                        _socket = null;
                        _reply?.TrySetException(new WebSocketException("Room socket closed."));
                    }
                }
                socket.Dispose();
            }
        }

        /// <summary>Aborts an interrupted connection so its receive operation can terminate.</summary>
        private void CloseSocket()
        {
            ClientWebSocket? socket;
            lock (_gate)
            {
                socket = _socket;
                _socket = null;
            }
            socket?.Abort();
            socket?.Dispose();
        }

        /// <summary>Ends the lifetime of this room transport.</summary>
        public void Dispose()
        {
            _disposed = true;
            CloseSocket();
        }
    }
}
