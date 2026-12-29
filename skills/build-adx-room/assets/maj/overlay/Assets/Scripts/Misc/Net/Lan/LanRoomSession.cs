using Cysharp.Threading.Tasks;
using MajdataPlay.Collections;
using MajdataPlay.Diagnostics;
using MajdataPlay.Scenes.Game;
using MajSimai;
using Newtonsoft.Json.Linq;
using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading;
using UnityEngine;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Owns LAN membership, chart preparation, scheduling, and score delivery across scenes.</summary>
    internal sealed class LanRoomSession : MonoBehaviour
    {
        /// <summary>The active session, if the selection screen has initialized it.</summary>
        internal static LanRoomSession? Instance { get; private set; }
        /// <summary>The latest membership snapshot.</summary>
        internal JObject? Room { get; private set; }
        /// <summary>Joinable MajdataPlay rooms on the configured server.</summary>
        internal JArray Rooms { get; private set; } = new();
        /// <summary>An action or transport error for the room panel.</summary>
        internal string Message { get; private set; } = string.Empty;
        /// <summary>Whether the session is processing a user action.</summary>
        internal bool Busy { get; private set; }
        /// <summary>Increases when panel data changes.</summary>
        internal int Revision { get; private set; }
        /// <summary>The current server phase.</summary>
        internal string Phase => (string?)Room?["phase"] ?? string.Empty;
        /// <summary>Whether this membership uses the cloud WebSocket protocol.</summary>
        internal bool IsCloud => _client?.IsCloud == true;
        /// <summary>The latest clock round trip used for scheduling.</summary>
        internal double PingMs => _clock.RoundTrip;
        /// <summary>The local ready status reported after Game finishes preloading.</summary>
        private int _loadedRound;
        /// <summary>Owns cancellation of the current action without leaving the room.</summary>
        private CancellationTokenSource? _action;
        /// <summary>The chart already considered for automatic preparation.</summary>
        private string? _autoPrepareId;
        /// <summary>The latest visible package-transfer feedback.</summary>
        internal string Transfer { get; private set; } = string.Empty;
        /// <summary>Present only during a package download and its subsequent verification.</summary>
        internal ChartDownload? Download { get; private set; }
        /// <summary>Whether the host is publishing the chart that can be queued for preparation.</summary>
        internal bool IsPublishing { get; private set; }
        /// <summary>Whether the host requested readiness for the chart being shared.</summary>
        internal bool ReadyQueued { get; private set; }
        /// <summary>The share's transfer fraction, once bytes begin uploading.</summary>
        internal float? UploadProgress { get; private set; }
        /// <summary>Whether the readiness button can act or queue readiness for the current share.</summary>
        internal bool CanToggleReady => !RandomRoom && Phase == "lobby" && (IsPublishing ? IsHost && _action?.IsCancellationRequested != true :
            !Busy && ChartId.Length > 0);
        /// <summary>Whether the local cloud connection is attempting recovery.</summary>
        internal bool IsReconnecting => IsCloud && _failures > 0;
        /// <summary>The local pre-roll duration advertised to the room in milliseconds.</summary>
        private double _loadedLeadIn;
        /// <summary>Consecutive transport failures used for reconnect backoff.</summary>
        private int _failures;
        /// <summary>Whether native score counters have changed since delivery.</summary>
        private bool _scoreDirty;
        /// <summary>The monotonic timestamp of the most recent score delivery.</summary>
        private double _lastScoreSent;
        /// <summary>The current room code.</summary>
        internal string Code => (string?)Room?["code"] ?? string.Empty;
        /// <summary>The room chart and difficulty identity.</summary>
        internal string ChartId => (string?)Room?["chartId"] ?? string.Empty;
        /// <summary>The selected song object, if the host has shared a chart.</summary>
        internal JObject? RoomSong => Room?["song"] as JObject;
        /// <summary>The local player's room entry.</summary>
        internal JToken? Player => Room?["players"]?.FirstOrDefault(p => JToken.DeepEquals(p["id"], Room?["you"]));
        /// <summary>Whether this member presently hosts the room.</summary>
        internal bool IsHost => Room is not null && JToken.DeepEquals(Room["host"], Room["you"]);
        /// <summary>The local player has prepared the exact current chart.</summary>
        internal bool Ready => (bool?)Player?["ready"] == true && _preparedId == ChartId;
        /// <summary>Whether the server reports every member ready.</summary>
        internal bool AllReady => Room?["players"] is JArray { Count: > 0 } players && players.All(p => (bool?)p["ready"] == true);
        /// <summary>Whether this room supports chat, host handoff and archived scores.</summary>
        internal bool Controls => (bool?)Room?["roomControls"] == true && IsCloud;
        /// <summary>Whether all members submit nominations before automatic loading.</summary>
        internal bool RandomRoom => (string?)Room?["roomType"] == "random";
        /// <summary>Last message read in this membership, preserved across scene changes.</summary>
        internal string? ReadMessage { get; set; }
        /// <summary>Latest settled game returned by the ADX service.</summary>
        internal JObject? LastResult => Room?["lastResult"] as JObject;
        /// <summary>The local package frozen when the player nominated a song.</summary>
        private (byte[] Bytes, string Content, string Hash, string Slot)? _nomination;
        /// <summary>Last automatic upload attempt, allowing a manual retry on failure.</summary>
        private int _deliveryRound;
        /// <summary>Whether the service is waiting for our winning chart.</summary>
        internal bool MustDeliver => Phase == "drawing" && ChartId.Length == 0 &&
            Room?["draw"] is JObject draw && draw["winnerId"] is JValue &&
            JToken.DeepEquals(draw["winnerId"], Room["you"]) && _nomination is { } package &&
            draw["candidates"] is JArray candidates && candidates.OfType<JObject>().Any(item =>
                JToken.DeepEquals(item["playerId"], Room["you"]) && (string?)item["chartHash"] == package.Content &&
                (string?)item["difficulty"] == package.Slot);

        /// <summary>Allows retrying a failed random download before the loading deadline.</summary>
        internal bool CanRetryDraw => RandomRoom && Phase == "loading" && !Busy && _autoPrepareId == ChartId &&
            ChartId.Length > 0 && _preparedId != ChartId && (bool?)Player?["inRound"] == true;

        /// <summary>Retries delivery or preparation for the current draw.</summary>
        internal void RetryDraw()
        {
            if (CanRetryDraw)
            {
                _autoPrepareId = null;
            }
            else
            {
                DeliverDraw();
            }
        }

        /// <summary>Seconds remaining until the synchronized draw reveal.</summary>
        internal double RevealDelay => Room?["draw"] is JObject draw && (double?)draw["revealAt"] is { } reveal
            ? (_clock.ToLocal(reveal) - LanRoomClient.Now) / 1000d : 0;

        /// <summary>Whether this room waits for each player to return from their own results.</summary>
        internal bool IndividualReturn => (bool?)Room?["individualReturn"] == true;
        /// <summary>Whether this player can leave the current results without changing other players' views.</summary>
        internal bool CanReturn => IndividualReturn && ((Controls && Phase == "lobby") ||
            (Phase is "playing" or "results") &&
            (bool?)Player?["returned"] != true && ((bool?)Player?["finished"] == true || (bool?)Player?["abandoned"] == true));
        /// <summary>The chart image approved by the room server.</summary>
        internal Texture2D? Cover { get; private set; }
        /// <summary>The protocol round number.</summary>
        private int Round => (int?)Room?["round"] ?? 0;
        /// <summary>The room song's ZIP digest.</summary>
        private string PackageId => (string?)RoomSong?["id"] ?? string.Empty;
        /// <summary>The prefix common to all member endpoints.</summary>
        private string RoomPath => "/api/room/" + Code;

        /// <summary>Transport for the current configured server.</summary>
        private LanRoomClient? _client;
        /// <summary>Credential scoped to the current room.</summary>
        private string? _member;
        /// <summary>Cancels actions and polls that belong to a room the player has already left.</summary>
        private CancellationTokenSource _membershipWork = new();
        /// <summary>Prepared, validated local chart backed by the bounded LAN cache.</summary>
        private SongDetail? _prepared;
        /// <summary>Chart and difficulty bound to the prepared chart.</summary>
        private string? _preparedId;
        private string? _personalSlot;

        /// <summary>Only local preparation uses the override. The protocol always uses the room ChartId.</summary>
        internal string PlaySlot => _personalSlot ?? (string?)RoomSong?["difficulty"] ?? string.Empty;
        internal bool CanChooseSlot => !RandomRoom && Phase == "lobby" && !Busy && !IsPublishing &&
            ChartId.Length > 0 && (bool?)Player?["ready"] == false;

        internal bool HasSlot(int slot) => slot >= 1 && slot <= 7 &&
            (RoomSong?["options"] as JObject)?[slot.ToString(CultureInfo.InvariantCulture)]?.Type == JTokenType.String;

        internal void ChooseSlot(string chart, int slot)
        {
            if (chart != ChartId || !CanChooseSlot || !HasSlot(slot)) return;
            var next = slot.ToString(CultureInfo.InvariantCulture);
            if (next == PlaySlot) return;
            _personalSlot = next;
            _preparedId = null;
            _autoPrepareId = chart;
            Revision++;
            Run(token => PrepareChartAsync(false, token));
        }
        /// <summary>Validated difficulty to use when entering the game.</summary>
        private ChartLevel _level;
        /// <summary>Prevents redundant work when the same cover is requested.</summary>
        private string? _coverId;
        /// <summary>Next monotonic poll deadline.</summary>
        private double _nextPoll;
        /// <summary>Whether a poll, score, or thumbnail request is underway.</summary>
        private bool _polling;
        /// <summary>Whether the OS has paused the application.</summary>
        private bool _backgrounded;
        /// <summary>The last round for which this device has entered Game or missed the deadline.</summary>
        private int _attemptedRound;
        /// <summary>The local round currently owned by a Game scene.</summary>
        private LanGameRound? _playing;
        /// <summary>The last native score snapshot.</summary>
        private LanScore? _score;
        /// <summary>The score status pending delivery.</summary>
        private string? _scoreStatus;
        /// <summary>Monotonically increasing update number scoped to a round.</summary>
        private int _sequence;
        /// <summary>Latest server offset and the quality of the best recent sample.</summary>
        private readonly LanRoomClock _clock = new();

        /// <summary>Ensures one room service survives normal game scene transitions.</summary>
        /// <returns>The running room service.</returns>
        internal static LanRoomSession GetOrCreate()
        {
            if (Instance == null)
            {
                var service = new GameObject("LAN Room Session");
                Instance = service.AddComponent<LanRoomSession>();
                DontDestroyOnLoad(service);
            }
            return Instance;
        }

        /// <summary>Lists joinable rooms or enters the requested room.</summary>
        /// <param name="address">The provisioned HTTPS IP address.</param>
        /// <param name="name">The player's room nickname.</param>
        /// <param name="code">A four-digit room code for joining.</param>
        /// <param name="action">One of list, create, or join.</param>
        /// <param name="password">The optional cloud-room password, retained only by the live connection form.</param>
        /// <param name="roomType">Requested host policy or random selection on capable servers.</param>
        /// <param name="rememberGuest">Keep the local guest name separate from account names.</param>
        internal void Connect(string address, string name, string code, string action, string password = "", string roomType = "fixed", bool rememberGuest = true)
        {
            Run(async token =>
            {
                var client = new LanRoomClient(address);
                var trustKey = "LanRoomFingerprint:" + client.Authority;
                var legacyAddress = PlayerPrefs.GetString("LanRoomAddress");
                var legacyFingerprint = PlayerPrefs.GetString("LanRoomFingerprint");
                if (legacyFingerprint.Length > 0 && Uri.TryCreate(legacyAddress, UriKind.Absolute, out var legacyUri))
                {
                    var legacyKey = "LanRoomFingerprint:" + legacyUri.GetLeftPart(UriPartial.Authority);
                    if (!PlayerPrefs.HasKey(legacyKey))
                    {
                        PlayerPrefs.SetString(legacyKey, legacyFingerprint);
                        PlayerPrefs.Save();
                    }
                }
                client.RestoreTrust(PlayerPrefs.GetString(trustKey));
                if (action == "list" || client.Fingerprint.Length == 0)
                {
                    var rooms = await client.DiscoverAsync(token);
                    token.ThrowIfCancellationRequested();
                    Rooms = rooms;
                    PlayerPrefs.SetString(trustKey, client.Fingerprint);
                    PlayerPrefs.Save();
                }
                if (action == "list")
                {
                    Message = Rooms.Count == 0 ? "No joinable rooms." : string.Empty;
                }
                else
                {
                    if (name.Trim().Length is 0 or > 18 || (action == "join" &&
                        (code.Length != 4 || code.Any(c => c is < '0' or > '9'))))
                    {
                        throw new ArgumentException("Enter a nickname and, to join, a four-digit room code.");
                    }
                    var entry = new JObject { ["name"] = name.Trim(), ["code"] = code, ["client"] = "majdata",
                        ["nativeStart"] = true, ["nativeScores"] = true, ["individualReturn"] = true,
                        ["password"] = password };
                    if (client.IsCloud)
                    {
                        entry["roomControls"] = true;
                        entry["randomSelection"] = true;
                    }
                    if (action == "create" && roomType != "fixed")
                    {
                        if (!client.RoomTypes)
                        {
                            throw new ArgumentException("This server only supports standard rooms.");
                        }
                        entry["roomType"] = roomType;
                    }
                    var result = await client.JsonAsync("/api/" + action, null, entry, token);
                    token.ThrowIfCancellationRequested();
                    ResetRoom();
                    _client = client;
                    _client.DownloadProgress = progress =>
                    {
                        if (_client == client && Download is { } current)
                        {
                            Download = progress.Total > 0 ? progress : progress with { Total = current.Total };
                            Revision++;
                        }
                    };
                    _client.UploadProgress = (progress, speed) =>
                    {
                        var fraction = Mathf.Clamp01(progress);
                        if (IsPublishing)
                        {
                            UploadProgress = fraction;
                        }
                        Transfer = $"{fraction:P0} · {speed / 1048576:F1} MiB/s";
                        Revision++;
                    };
                    _member = (string?)result.Json["token"];
                    Accept((JObject)result.Json["room"]!, result.Sent, result.Received);
                    // Open the room socket before auto-preparation can occupy the action queue.
                    // Otherwise both sides see the new member as offline for the whole ZIP download.
                    if (IsCloud && ChartId.Length > 0)
                    {
                        PollAsync(_membershipWork.Token).Forget();
                    }
                }
                PlayerPrefs.SetString("LanRoomAddress", client.Authority);
                PlayerPrefs.SetString(trustKey, client.Fingerprint);
                if (rememberGuest) PlayerPrefs.SetString("LanRoomName", name.Trim());
                PlayerPrefs.Save();
            });
        }

        /// <summary>Uploads the host's current local song and selections as one chart identity.</summary>
        /// <param name="song">The song selected in the normal song list.</param>
        /// <param name="level">The selected difficulty.</param>
        internal void Publish(ISongDetail? song, ChartLevel level)
        {
            if ((!RandomRoom && !IsHost) || Phase != "lobby")
            {
                return;
            }
            Run(async token =>
            {
                if (song is not SongDetail local)
                {
                    throw new ArgumentException("Select a local chart in the song list first.");
                }
                var slot = ((int)level + 1).ToString(CultureInfo.InvariantCulture);
                var cloud = IsCloud;
                var nominating = RandomRoom;
                string? thumbnail = null;
                var package = await UniTask.RunOnThreadPool(() =>
                {
                    var packed = LanChartPackage.Create(local, cloud, token);
                    if (nominating)
                    {
                        thumbnail = LanChartPackage.CreateThumbnail(packed.Bytes);
                    }
                    return (packed.Bytes, packed.Content, Hash: LanRoomClient.Hash(packed.Bytes));
                }, cancellationToken: token);
                if (RandomRoom)
                {
                    if (Phase != "lobby")
                    {
                        return;
                    }
                    var vote = new JObject
                    {
                        ["chartHash"] = package.Content, ["title"] = local.Title, ["difficulty"] = slot
                    };
                    if (thumbnail != null)
                    {
                        vote["thumbnail"] = thumbnail;
                    }
                    await Request("nominate", vote, token);
                    _nomination = (package.Bytes, package.Content!, package.Hash, slot);
                    return;
                }
                await SharePackageAsync(package, slot, null, token);
            }, publishing: !RandomRoom);
        }

        /// <summary>Shares the selected ZIP, binding a winning nomination to its original round.</summary>
        /// <param name="package">Frozen ZIP, content digest and transfer digest.</param>
        /// <param name="slot">One-based chart difficulty.</param>
        /// <param name="drawRound">Winning draw number, or null for an ordinary selection.</param>
        /// <param name="token">Cancels the transfer.</param>
        /// <returns>The pending share.</returns>
        private async UniTask SharePackageAsync((byte[] Bytes, string? Content, string Hash) package,
            string slot, int? drawRound, CancellationToken token)
        {
            var cloud = IsCloud;
            var found = false;
            if (cloud)
            {
                var query = new JObject { ["chartHash"] = package.Content, ["difficulty"] = slot };
                if (drawRound.HasValue)
                {
                    query["round"] = drawRound.Value;
                }
                var check = await _client!.JsonAsync(RoomPath + "/check", _member, query, token);
                found = (bool?)check.Json["exists"] != false;
                if (found)
                {
                    Accept(check.Json, check.Sent, check.Received);
                }
            }
            if (!found)
            {
                await Request("upload", null, token, package.Bytes, slot, package.Content, package.Hash, drawRound);
            }

            // A deduplicated cloud ZIP can have a different package hash but the same resource identity.
            var selection = ChartId;
            var matches = (string?)RoomSong?["difficulty"] == slot &&
                (cloud ? (string?)RoomSong?["chartHash"] == package.Content : PackageId == package.Hash);
            if (matches)
            {
                await UniTask.RunOnThreadPool(() =>
                {
                    using var cached = LanChartPackage.Import(package.Bytes, package.Hash, token, package.Content);
                }, cancellationToken: token);
            }
            token.ThrowIfCancellationRequested();
            var queued = FinishPublication();
            Revision++;
            if (queued && matches && ChartId == selection && Phase == "lobby" && IsHost && !Ready)
            {
                await PrepareChartAsync(true, token);
            }
        }

        /// <summary>Uploads the elected chart once, including when a guest wins the draw.</summary>
        internal void DeliverDraw()
        {
            if (Busy || !MustDeliver || _nomination is not { } package)
            {
                return;
            }
            var round = Round;
            _deliveryRound = round;
            Run(token => SharePackageAsync((package.Bytes, package.Content, package.Hash), package.Slot, round, token),
                publishing: true);
        }

        /// <summary>Submits an extended room action through the same serialized connection as readiness.</summary>
        /// <param name="action">A room control command.</param>
        /// <param name="body">The command parameters.</param>
        /// <param name="completed">Invoked after the server accepts the command.</param>
        internal void Control(string action, JObject body, Action? completed = null)
        {
            if (!Controls || _member is null)
            {
                return;
            }
            Run(async token =>
            {
                await Request(action, body, token);
                completed?.Invoke();
            });
        }

        /// <summary>Prepares and validates the selected chart before marking this member ready.</summary>
        internal void ToggleReady()
        {
            if (!CanToggleReady)
            {
                return;
            }
            if (IsPublishing)
            {
                ReadyQueued = !ReadyQueued;
                Revision++;
                return;
            }
            Run(token => PrepareChartAsync(true, token));
        }

        /// <summary>Clears share state and consumes any readiness requested during this share.</summary>
        /// <returns>Whether readiness had been queued.</returns>
        private bool FinishPublication()
        {
            var queued = ReadyQueued;
            ReadyQueued = false;
            IsPublishing = false;
            UploadProgress = null;
            return queued;
        }

        /// <summary>Prepares the authorized package and optionally marks the player ready.</summary>
        /// <param name="ready">Whether this is the player's explicit readiness action.</param>
        /// <param name="token">Cancels the transfer and parsing.</param>
        /// <returns>The preparation operation.</returns>
        private async UniTask PrepareChartAsync(bool ready, CancellationToken token)
        {
            var id = ChartId;
            if (ready && Ready)
            {
                await Request("ready", new JObject { ["chartId"] = id, ["ready"] = false }, token);
                return;
            }
            if (_prepared is not null && _preparedId == id)
            {
                if (ready)
                {
                    await Request("ready", new JObject { ["chartId"] = id, ["ready"] = true }, token);
                }
                return;
            }
            var hash = PackageId;
            var slot = PlaySlot;
            var roomSlot = (string?)RoomSong?["difficulty"];
            if (!int.TryParse(slot, NumberStyles.None, CultureInfo.InvariantCulture, out var number) ||
                !Enum.IsDefined(typeof(ChartLevel), number - 1) || id != hash + ":" + roomSlot ||
                (_personalSlot != null && !HasSlot(number)))
            {
                throw new ArgumentException("This room has no supported chart difficulty.");
            }
            var contentHash = IsCloud ? (string?)RoomSong?["chartHash"] : null;
            var cached = await UniTask.RunOnThreadPool(() => LanChartPackage.OpenCached(contentHash ?? hash, token, contentHash is not null),
                cancellationToken: token);
            if (cached is null)
            {
                var size = (long?)RoomSong?["bytes"] ?? 0;
                var total = size is > 0 and <= LanChartPackage.MaxPackageBytes ? size : 0;
                Download = new ChartDownload(0, total, 0);
                Revision++;
                byte[] bytes;
                try
                {
                    bytes = await _client!.PackageAsync(RoomPath + "/package", _member!, hash, token);
                }
                catch (LanRoomException error) when (IsCloud && error.Status == 0)
                {
                    Download = new ChartDownload(0, total, 0);
                    Revision++;
                    await UniTask.Delay(600, cancellationToken: token);
                    bytes = await _client!.PackageAsync(RoomPath + "/package", _member!, hash, token);
                }
                token.ThrowIfCancellationRequested();
                Download = new ChartDownload(bytes.Length, bytes.Length, 0, Complete: true);
                Revision++;
                cached = await UniTask.RunOnThreadPool(() => LanChartPackage.Import(bytes, hash, token, contentHash),
                    cancellationToken: token);
            }
            var level = number - 1;
            try
            {
                var chart = await SimaiParser.ParseChartAsync(cached.Levels[level], cached.Designers[level],
                    cached.GetChartText(level));
                if (chart.IsEmpty)
                {
                    throw new ArgumentException("The selected chart is empty.");
                }
                await UniTask.SwitchToMainThread();
                token.ThrowIfCancellationRequested();
            }
            catch
            {
                cached.Dispose();
                throw;
            }
            if (ChartId != id || slot != PlaySlot)
            {
                cached.Dispose();
                throw new InvalidOperationException("The selected chart changed while preparing.");
            }
            _prepared?.Dispose();
            _prepared = cached;
            _level = (ChartLevel)level;
            _preparedId = id;
            if (ready)
            {
                await Request("ready", new JObject { ["chartId"] = id, ["ready"] = true }, token);
            }
        }

        /// <summary>Cancels the active chart transfer or preparation action.</summary>
        internal void CancelAction()
        {
            _action?.Cancel();
        }

        /// <summary>Sends a host or member action using the current room selection.</summary>
        /// <param name="action">The protocol action.</param>
        internal void Act(string action)
        {
            if (_member is null)
            {
                return;
            }
            Run(async token =>
            {
                await Request(action, action == "start" ? new JObject { ["chartId"] = ChartId } : new JObject(), token);
            });
        }

        /// <summary>Removes a selected player as the cloud room host.</summary>
        /// <param name="playerId">The target's public identifier.</param>
        internal void Kick(string playerId)
        {
            if (IsCloud && IsHost && Phase == "lobby")
            {
                Run(token => Request("kick", new JObject { ["playerId"] = playerId }, token));
            }
        }

        /// <summary>Leaves on this device immediately and sends a best-effort notice to the old room.</summary>
        internal void LeaveRoom()
        {
            var client = _client;
            var member = _member;
            var leavePath = RoomPath + "/leave";
            _membershipWork.Cancel();
            _membershipWork.Dispose();
            _membershipWork = new CancellationTokenSource();
            Busy = false;
            _polling = false;
            _nextPoll = 0;
            Message = string.Empty;
            Rooms = new JArray();
            ResetRoom();
            if (client is not null && member is not null)
            {
                NotifyLeaveAsync(client, member, leavePath, this.GetCancellationTokenOnDestroy()).Forget();
            }
        }

        /// <summary>Attempts to remove the old membership even though it has already been dropped on this device.</summary>
        /// <param name="client">The transport attached to the departed room.</param>
        /// <param name="member">The departed member's credential.</param>
        /// <param name="path">The old room's leave endpoint.</param>
        /// <param name="token">Cancels the notice when the service is destroyed.</param>
        private static async UniTask NotifyLeaveAsync(LanRoomClient client, string member, string path, CancellationToken token)
        {
            try
            {
                await client.JsonAsync(path, member, new JObject(), token);
            }
            catch (LanRoomException)
            {
                // The server removes disconnected memberships when they expire.
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested)
            {
            }
        }

        /// <summary>Acknowledges only this player's results, then exits their local results scene.</summary>
        /// <param name="onReturned">Called on the main thread after the server accepts the acknowledgement.</param>
        internal void ReturnToPreparation(Action onReturned)
        {
            if (!CanReturn)
            {
                return;
            }
            if (Controls && Phase == "lobby")
            {
                onReturned();
                return;
            }
            Run(async token =>
            {
                await Request("again", new JObject { ["round"] = Round }, token);
                onReturned();
            });
        }

        /// <summary>Claims a scheduled round once, allowing the Game scene to prepare before the shared audio start.</summary>
        /// <param name="song">The validated song to load.</param>
        /// <param name="level">The locked chart difficulty.</param>
        /// <param name="round">The local timeline bookmark for this game.</param>
        /// <returns>Whether the caller should enter Game now.</returns>
        internal bool TryStart(out ISongDetail song, out ChartLevel level, out LanGameRound round)
        {
            song = null!;
            level = _level;
            round = default;
            if (Phase is not ("loading" or "scheduled" or "playing") || Round <= _attemptedRound ||
                Controls && (bool?)Player?["inRound"] != true ||
                (bool?)Player?["abandoned"] == true || (bool?)Player?["finished"] == true ||
                _prepared is null || !Ready || IsCloud && Phase != "loading")
            {
                return false;
            }
            _attemptedRound = Round;
            var start = (double?)Room?["startAt"];
            round = new LanGameRound(Round, start.HasValue ? _clock.ToLocal(start.Value) : 0, IsCloud);
            if (_backgrounded || !IsCloud && round.StartAt - LanRoomClient.Now < 1500)
            {
                Abandon(round, "Missed the synchronized start.");
                return false;
            }
            _playing = round;
            song = _prepared;
            return true;
        }

        /// <summary>Checks whether a scheduled game can still start or continue.</summary>
        /// <param name="round">The Game scene's room round.</param>
        /// <returns>Whether the room still accepts this player's scores.</returns>
        internal bool OwnsRound(LanGameRound round)
        {
            return _playing == round && (!Controls || (bool?)Player?["inRound"] == true) && !_backgrounded && Round == round.Number && _scoreStatus != "abandoned" &&
                Phase is "loading" or "scheduled" or "playing" && (bool?)Player?["abandoned"] != true;
        }

        /// <summary>Queues the local Game scene's completion of chart preparation.</summary>
        /// <param name="round">The round being prepared.</param>
        /// <param name="seconds">The music's local pre-roll duration.</param>
        internal void MarkLoaded(LanGameRound round, double seconds)
        {
            if (round.Cloud && OwnsRound(round))
            {
                _loadedRound = round.Number;
                _loadedLeadIn = Math.Ceiling(seconds * 1000);
                _nextPoll = 0;
            }
        }

        /// <summary>Reads the shared chart-zero timestamp after all clients preload.</summary>
        /// <param name="round">The game scene's room round.</param>
        /// <returns>The local target time, or null until the server schedules it.</returns>
        internal double? ScheduledStart(LanGameRound round)
        {
            if (!round.Cloud)
            {
                return round.StartAt;
            }
            return OwnsRound(round) && _clock.HasSample && (double?)Room?["startAt"] is { } start ? _clock.ToLocal(start) : null;
        }

        /// <summary>Queues a native judgment snapshot; a terminal score stays queued until acknowledged.</summary>
        /// <param name="round">The Game scene's room round.</param>
        /// <param name="score">The original game score counters.</param>
        /// <param name="finished">Whether the player has judged the entire chart.</param>
        internal void Report(LanGameRound round, LanScore score, bool finished)
        {
            if (_playing != round || _scoreStatus is "finished" or "abandoned")
            {
                return;
            }
            _scoreStatus = finished ? "finished" : "playing";
            _scoreDirty |= _score is null || (_score.Value with { progressMs = 0 }) != (score with { progressMs = 0 });
            _score = score;
            if (finished)
            {
                _nextPoll = 0;
            }
            else if (round.Cloud && _scoreDirty)
            {
                _nextPoll = Math.Min(_nextPoll, Math.Max(LanRoomClient.Now, _lastScoreSent + 650));
            }
        }

        /// <summary>Marks a missed start, explicit exit, or backgrounded game as unfinished.</summary>
        /// <param name="round">The affected room round.</param>
        /// <param name="reason">The local explanation shown on the room panel.</param>
        internal void Abandon(LanGameRound round, string reason)
        {
            if (Round != round.Number || _scoreStatus is "finished" or "abandoned")
            {
                return;
            }
            _scoreStatus = "abandoned";
            _nextPoll = 0;
            Message = reason;
            Revision++;
        }

        private void Update()
        {
            if (_client?.TakePush() is { } push)
            {
                Accept(push, 0, 0);
            }
            if (!_backgrounded && !Busy && !_polling && Phase == "drawing" && _deliveryRound != Round && MustDeliver)
            {
                DeliverDraw();
            }
            var prepareDraw = RandomRoom && (Phase is "drawing" or "loading") && (bool?)Player?["inRound"] == true;
            if (IsCloud && (Phase == "lobby" || prepareDraw) && !Busy && !_polling && !_backgrounded && ChartId.Length > 0 &&
                _preparedId != ChartId && _autoPrepareId != ChartId)
            {
                _autoPrepareId = ChartId;
                Run(token => PrepareChartAsync(false, token));
            }
            if (_member is not null && !Busy && !_polling && LanRoomClient.Now >= _nextPoll)
            {
                PollAsync(_membershipWork.Token).Forget();
            }
            if (_member is not null && !Busy && !_backgrounded && (Phase == "lobby" || prepareDraw) && _coverId != PackageId &&
                (!IsCloud || _autoPrepareId == ChartId || _preparedId == ChartId))
            {
                UpdateCoverAsync(_membershipWork.Token).Forget();
            }
        }

        private void OnApplicationPause(bool paused)
        {
            _backgrounded = paused;
        }

        private void OnDestroy()
        {
            _membershipWork.Cancel();
            _membershipWork.Dispose();
            ResetRoom();
            Instance = null;
        }

        /// <summary>Runs player actions serially so transport and the prepared chart share one state owner.</summary>
        /// <param name="operation">The cancellable player action.</param>
        /// <param name="publishing">Whether the action is sharing a new chart.</param>
        private void Run(Func<CancellationToken, UniTask> operation, bool publishing = false)
        {
            if (Busy)
            {
                return;
            }
            Busy = true;
            IsPublishing = publishing;
            Transfer = string.Empty;
            Message = string.Empty;
            Revision++;
            ExecuteAsync(operation, _membershipWork.Token).Forget();
        }

        /// <summary>Executes a player action after any current poll completes.</summary>
        /// <param name="operation">The action to perform.</param>
        /// <param name="token">Cancels work when the service is destroyed.</param>
        private async UniTask ExecuteAsync(Func<CancellationToken, UniTask> operation, CancellationToken token)
        {
            using var action = CancellationTokenSource.CreateLinkedTokenSource(token);
            _action = action;
            try
            {
                while (_polling)
                {
                    await UniTask.Yield(action.Token);
                }
                await operation(action.Token);
            }
            catch (OperationCanceledException) when (action.IsCancellationRequested)
            {
            }
            catch (Exception error)
            {
                await UniTask.SwitchToMainThread();
                if (!token.IsCancellationRequested)
                {
                    OnError(error);
                }
            }
            finally
            {
                await UniTask.SwitchToMainThread();
                if (_action == action)
                {
                    _action = null;
                }
                if (!token.IsCancellationRequested)
                {
                    Busy = false;
                    Download = null;
                    FinishPublication();
                    Transfer = string.Empty;
                    _nextPoll = 0;
                    Revision++;
                }
            }
        }

        /// <summary>Maintains membership and delivers score updates on the polling cadence.</summary>
        /// <param name="token">Cancels requests on destruction.</param>
        private async UniTask PollAsync(CancellationToken token)
        {
            _polling = true;
            try
            {
                if (IsCloud && _loadedRound == Round && Phase == "loading" && (bool?)Player?["loaded"] != true &&
                    _scoreStatus != "abandoned")
                {
                    await Request("loaded", new JObject { ["round"] = Round, ["chartId"] = ChartId,
                        ["leadInMs"] = _loadedLeadIn }, token);
                }
                else if ((Phase is "playing" or "results" || IsCloud && (Phase is "loading" or "scheduled")) &&
                    _scoreStatus is { } status && (status == "abandoned" || Phase is "playing" or "results") &&
                    (bool?)Player?["finished"] != true && (bool?)Player?["abandoned"] != true &&
                    (!IsCloud || status != "playing" || _scoreDirty || LanRoomClient.Now - _lastScoreSent >= 1000))
                {
                    var payload = new JObject { ["round"] = Round, ["sequence"] = ++_sequence, ["status"] = status };
                    if (_score is { } score)
                    {
                        payload["gameScore"] = score.ToJson();
                    }
                    var sentScore = _score;
                    await Request("score", payload, token);
                    if (_score == sentScore)
                    {
                        _scoreDirty = false;
                    }
                    _lastScoreSent = LanRoomClient.Now;
                }
                else
                {
                    await Request(string.Empty, null, token);
                }
                if (_failures > 0)
                {
                    _failures = 0;
                    Message = string.Empty;
                    Revision++;
                }
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested)
            {
            }
            catch (LanRoomException error) when (error.Status == 404 && !token.IsCancellationRequested)
            {
                ResetRoom();
                OnError(error);
            }
            catch (Exception error)
            {
                if (!token.IsCancellationRequested)
                {
                    _failures++;
                    if (IsCloud && _failures == 3 && _client is { } client && _member is { } member)
                    {
                        try
                        {
                            await client.JsonAsync(RoomPath, member, null, token);
                        }
                        catch (LanRoomException expiry) when (expiry.Status is 401 or 404)
                        {
                            ResetRoom();
                        }
                        catch (LanRoomException)
                        {
                        }
                    }
                    OnError(error);
                }
            }
            finally
            {
                if (!token.IsCancellationRequested)
                {
                    _polling = false;
                    var delay = IsCloud ? (Phase switch
                    {
                        "lobby" or "results" => 5000,
                        "playing" when _scoreStatus == "playing" => _scoreDirty ? 650 : 1000,
                        "playing" => 5000,
                        _ => 300
                    }) : (Phase == "lobby" ? 2000 : 650);
                    if (_failures > 0 && IsCloud)
                    {
                        delay = (int)Math.Min(8000, 400 * Math.Pow(2, Math.Min(_failures, 5))) +
                            UnityEngine.Random.Range(0, 250);
                    }
                    _nextPoll = LanRoomClient.Now + delay;
                }
            }
        }

        /// <summary>Reads and displays the optional cover for the currently selected hash.</summary>
        /// <param name="token">Cancels the request on destruction.</param>
        private async UniTask UpdateCoverAsync(CancellationToken token)
        {
            var hash = PackageId;
            _coverId = hash;
            if ((bool?)RoomSong?["hasCover"] != true || !LanRoomClient.IsHash(hash))
            {
                return;
            }
            var member = _member!;
            var client = _client!;
            var path = RoomPath + "/cover";
            var contentHash = IsCloud ? (string?)RoomSong?["chartHash"] : null;
            try
            {
                byte[]? bytes = null;
                try
                {
                    bytes = await UniTask.RunOnThreadPool(() =>
                        LanChartPackage.ReadCachedCover(contentHash ?? hash, token, contentHash is not null), cancellationToken: token);
                }
                catch (Exception error) when (error is IOException or InvalidDataException or UnauthorizedAccessException or NotSupportedException)
                {
                    // A local cache read can fail independently of the room's published cover.
                }
                bytes ??= await client.CoverAsync(path, member, hash, token);
                await UniTask.SwitchToMainThread();
                token.ThrowIfCancellationRequested();
                if (PackageId != hash)
                {
                    return;
                }
                var texture = new Texture2D(2, 2);
                if (ImageConversion.LoadImage(texture, bytes, true))
                {
                    if (Cover != null)
                    {
                        Destroy(Cover);
                    }
                    Cover = texture;
                    Revision++;
                }
                else
                {
                    Destroy(texture);
                }
            }
            catch (LanRoomException)
            {
                // A thumbnail cannot prevent a player from preparing a song.
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested)
            {
            }
        }

        /// <summary>Requests an authenticated member endpoint and consumes its snapshot.</summary>
        /// <param name="action">The endpoint suffix, or empty to poll.</param>
        /// <param name="body">An action body, or null for GET.</param>
        /// <param name="token">Cancels the request.</param>
        /// <param name="zip">The optional chart upload bytes.</param>
        /// <param name="slot">The uploaded difficulty.</param>
        private async UniTask Request(string action, object? body, CancellationToken token, byte[]? zip = null,
            string? slot = null, string? chartHash = null, string? packageHash = null, int? drawRound = null)
        {
            var client = _client!;
            var path = action.Length == 0 ? RoomPath : RoomPath + "/" + action;
            (JObject Json, double Sent, double Received) response;
            try
            {
                response = client.IsCloud && zip is null
                    ? await client.SocketAsync(Code, _member!, action.Length == 0 ? "ping" : action, body, token)
                    : await client.JsonAsync(path, _member, body, token, zip, slot, chartHash, packageHash, drawRound);
            }
            finally
            {
                await UniTask.SwitchToMainThread();
            }
            token.ThrowIfCancellationRequested();
            Accept(response.Json, response.Sent, response.Received);
        }

        /// <summary>Applies only a newer room snapshot and updates the monotonic clock estimate.</summary>
        /// <param name="room">The response's room snapshot.</param>
        /// <param name="sent">Local request start, in milliseconds.</param>
        /// <param name="received">Local receipt time, in milliseconds.</param>
        private void Accept(JObject room, double sent, double received)
        {
            if (received > sent && (double?)room["serverNow"] is { } serverNow)
            {
                _clock.Observe(serverNow, sent, received);
            }
            if ((long?)room["snapshot"] is not { } version || version <= ((long?)Room?["snapshot"] ?? 0))
            {
                return;
            }
            var oldPhase = Phase;
            var oldRound = Round;
            var oldHash = PackageId;
            var previousChart = ChartId;
            Room = room;
            if (previousChart != ChartId)
            {
                _personalSlot = null;
                _preparedId = null;
                _autoPrepareId = null;
            }
            if (Phase == "lobby" && oldPhase != Phase)
            {
                _nomination = null;
                _deliveryRound = 0;
            }
            if (oldPhase is "drawing" or "loading" or "scheduled" && Phase == "lobby" &&
                ((string?)room["roundError"] ?? (LastResult?["round"]?.Value<int>() == Round ? (string?)LastResult?["roundError"] : null)) is { } failure)
            {
                Message = failure;
            }
            if (oldRound != Round || (Phase == "lobby" && oldPhase != Phase))
            {
                _playing = null;
                _score = null;
                _scoreStatus = null;
                _sequence = 0;
                _loadedRound = 0;
                _scoreDirty = false;
            }
            if (oldPhase != Phase || oldRound != Round)
            {
                _nextPoll = 0;
            }
            if (oldHash != PackageId && Cover != null)
            {
                Destroy(Cover);
                Cover = null;
            }
            Revision++;
        }

        /// <summary>Updates the visible error and releases expired memberships.</summary>
        /// <param name="error">The transport or local chart error.</param>
        private void OnError(Exception error)
        {
            if (_member is not null && error is LanRoomException roomError &&
                (roomError.Status == 401 || !IsCloud && roomError.Status == 403))
            {
                ResetRoom();
            }
            Message = error.Message;
            MajDebug.LogWarning(nameof(LanRoomSession), "LAN room operation failed: " + error.GetType().Name);
            Revision++;
        }

        /// <summary>Clears private membership and resources without interrupting the normal song library.</summary>
        private void ResetRoom()
        {
            _nomination = null;
            _deliveryRound = 0;
            Download = null;
            ReadMessage = null;
            Room = null;
            _member = null;
            _client?.Disconnect();
            _client = null;
            FinishPublication();
            _failures = 0;
            _loadedRound = 0;
            _autoPrepareId = null;
            _scoreDirty = false;
            _prepared?.Dispose();
            _prepared = null;
            _personalSlot = null;
            _preparedId = null;
            _attemptedRound = 0;
            _playing = null;
            _score = null;
            _scoreStatus = null;
            _sequence = 0;
            _clock.Reset();
            _coverId = null;
            if (Cover != null)
            {
                Destroy(Cover);
                Cover = null;
            }
            Revision++;
        }
    }

    /// <summary>Locks one local Game scene to the shared chart-zero time.</summary>
    /// <param name="Number">The server round number.</param>
    /// <param name="StartAt">The shared chart zero in local monotonic milliseconds.</param>
    /// <param name="Cloud">Whether this round waits for all players to finish loading before scheduling.</param>
    internal readonly record struct LanGameRound(int Number, double StartAt, bool Cloud = false);

    /// <summary>Converts a server deadline using the best recent request midpoint sample.</summary>
    internal sealed class LanRoomClock
    {
        /// <summary>Milliseconds added to a local timestamp to obtain server time.</summary>
        private double _offset;
        /// <summary>Round-trip time of the selected sample.</summary>
        private double _rtt = double.PositiveInfinity;
        /// <summary>Local receipt time of the selected sample.</summary>
        private double _sampleAt;

        /// <summary>Records a more precise sample, or refreshes an old estimate.</summary>
        /// <param name="server">The server timestamp.</param>
        /// <param name="sent">Local send time.</param>
        /// <param name="received">Local receipt time.</param>
        internal void Observe(double server, double sent, double received)
        {
            var rtt = received - sent;
            if (rtt <= _rtt || received - _sampleAt >= 12000)
            {
                _offset = server - (sent + rtt / 2);
                _rtt = rtt;
                _sampleAt = received;
            }
        }

        /// <summary>The round-trip time of the clock sample in milliseconds.</summary>
        internal double RoundTrip => _rtt;
        /// <summary>Whether the estimate has at least one usable sample.</summary>
        internal bool HasSample => double.IsFinite(_rtt);

        /// <summary>Converts a server deadline to a local monotonic timestamp.</summary>
        /// <param name="server">The server timestamp.</param>
        /// <returns>The corresponding local timestamp.</returns>
        internal double ToLocal(double server)
        {
            return server - _offset;
        }

        /// <summary>Resets the estimator when leaving or changing servers.</summary>
        internal void Reset()
        {
            _offset = 0;
            _rtt = double.PositiveInfinity;
            _sampleAt = 0;
        }
    }

    /// <summary>The native room score payload, using the original game percentages and counters.</summary>
    /// <param name="achievement">The game's DX achievement as a percentage.</param>
    /// <param name="dxScore">DX points earned so far.</param>
    /// <param name="maxDxScore">The full DX score for the chart.</param>
    /// <param name="combo">The current combo.</param>
    /// <param name="maxCombo">The best combo so far.</param>
    /// <param name="critical">Critical Perfects.</param>
    /// <param name="perfect">Perfects.</param>
    /// <param name="great">Greats.</param>
    /// <param name="good">Goods.</param>
    /// <param name="miss">Misses and Too Fast judgments.</param>
    /// <param name="fast">Fast judgments.</param>
    /// <param name="late">Late judgments.</param>
    /// <param name="progressMs">The approximate local song position.</param>
    /// <param name="fc">The original game's current Full Combo flag.</param>
    /// <param name="ap">The original game's current All Perfect flag.</param>
    internal readonly record struct LanScore(double achievement, long dxScore, long maxDxScore, long combo,
        long maxCombo, long critical, long perfect, long great, long good, long miss, long fast, long late,
        long progressMs = 0, bool fc = false, bool ap = false)
    {
        /// <summary>Encodes the score using the wire names, including in stripped Android builds.</summary>
        /// <returns>The full score snapshot.</returns>
        internal JObject ToJson()
        {
            return new JObject
            {
                [nameof(achievement)] = achievement,
                [nameof(dxScore)] = dxScore,
                [nameof(maxDxScore)] = maxDxScore,
                [nameof(combo)] = combo,
                [nameof(maxCombo)] = maxCombo,
                [nameof(critical)] = critical,
                [nameof(perfect)] = perfect,
                [nameof(great)] = great,
                [nameof(good)] = good,
                [nameof(miss)] = miss,
                [nameof(fast)] = fast,
                [nameof(late)] = late,
                [nameof(progressMs)] = progressMs,
                [nameof(fc)] = fc,
                [nameof(ap)] = ap
            };
        }
    }
}
