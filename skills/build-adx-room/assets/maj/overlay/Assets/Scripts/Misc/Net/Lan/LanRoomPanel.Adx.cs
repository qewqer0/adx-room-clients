#nullable enable
using MajdataPlay.Databases;
using Newtonsoft.Json.Linq;
using System;
using System.Linq;
using System.Collections.Generic;
using TMPro;
using UnityEngine;
using UnityEngine.UI;

namespace MajdataPlay.Net.Lan
{
    /// <summary>Additional controls negotiated with the ADX CloudRooms service.</summary>
    internal sealed partial class LanRoomPanel
    {
        /// <summary>Built-in service addresses. Custom addresses remain editable.</summary>
        private const string AdxServer = "https://rooms.example.org";
        /// <summary>Original Maj room service.</summary>
        private const string MajServer = "https://maj.example.org";
        /// <summary>Wire values in the order shown by the room type picker.</summary>
        private static readonly string[] RoomTypes = { "fixed", "rotation", "winner", "random" };
        /// <summary>Selected creation mode, discovery page and archive cursor.</summary>
        private int _roomType, _browserPage, _historyIndex = -1;
        /// <summary>The newest displayed chat page is zero.</summary>
        private int _chatPage;
        /// <summary>Header and connection controls.</summary>
        private Button _deviceAddress = null!, _typeButton = null!, _moreRooms = null!, _chatButton = null!, _historyButton = null!;
        /// <summary>Contextual room actions.</summary>
        private Button _policy = null!, _older = null!, _newer = null!, _retryDraw = null!;
        /// <summary>Per-player host handoff buttons.</summary>
        private Button[] _handoff = Array.Empty<Button>();
        /// <summary>Chat window and message composer.</summary>
        private RectTransform _chatBox = null!;
        /// <summary>Chat draft retained between snapshots.</summary>
        private TMP_InputField _draft = null!;
        /// <summary>Clipped chat lines and current page.</summary>
        private TMP_Text _messages = null!, _chatPageLabel = null!;
        /// <summary>Limits the draw title updates to the candidate animation rate.</summary>
        private int _drawFrame = -1;
        /// <summary>Frozen results for the player's own completed game.</summary>
        private JObject? _resultSnapshot;
        /// <summary>Round the local result scene belongs to.</summary>
        private int _resultRound;
        /// <summary>Returns the active archived scoreboard without changing the live room.</summary>
        private JObject? DisplayedResult => _results ? _resultSnapshot :
            _historyIndex >= 0 && _session.Room?["history"] is JArray history && _historyIndex < history.Count
                ? history[_historyIndex] as JObject : null;

        /// <summary>Sets a built-in server without sending any credentials to it.</summary>
        /// <param name="address">Server selected by the player.</param>
        private void SelectServer(string address)
        {
            _address.text = address;
            _password.text = _code.text = string.Empty;
            if (address == MajServer)
            {
                _roomType = 0;
                TextOf(_typeButton).text = TypeLabel(0);
            }
        }

        /// <summary>Invalidates room codes belonging to the previous server.</summary>
        private void ResetDiscovery()
        {
            _session.Rooms.Clear();
            _browserPage = 0;
            _drawn = -1;
        }

        /// <summary>Translates a protocol room type.</summary>
        /// <param name="kind">Server room type.</param>
        /// <returns>The local display label.</returns>
        private string RoomTypeLabel(string? kind) => kind switch
        {
            "rotation" => T("轮流当房主", "Rotation"),
            "winner" => T("胜者当房主", "Winner hosts"),
            "random" => T("随机选谱", "Random draw"),
            _ => T("固定房主", "Fixed host")
        };

        /// <summary>Displays the selected type on the creation form.</summary>
        /// <param name="index">Selected type index.</param>
        /// <returns>Type picker caption.</returns>
        private string TypeLabel(int index) => T("创建房型   ·   ", "Room type   ·   ") + RoomTypeLabel(RoomTypes[index]) + "    >";

        /// <summary>Selects the next room type.</summary>
        private void CycleRoomType()
        {
            _roomType = (_roomType + 1) % RoomTypes.Length;
            TextOf(_typeButton).text = TypeLabel(_roomType);
        }

        /// <summary>Builds the chat and archive overlays on top of the room dialog.</summary>
        /// <param name="card">Existing modal card.</param>
        private void BuildRoomControls(RectTransform card)
        {
            _resultRound = (int?)_session.Room?["round"] ?? 0;
            _chatButton = ButtonAt(card, T("聊天", "Chat"), 327, -18, 103, 40, () =>
            {
                _chatPage = 0;
                _chatBox.gameObject.SetActive(true);
                _drawn = -1;
            });
            _historyButton = ButtonAt(card, T("战绩", "History"), 438, -18, 103, 40, () => SetHistory(_historyIndex < 0 ? 0 : -1));
            _policy = ButtonAt(_room, string.Empty, 242, -503, 219, 46, () =>
            {
                var current = Array.IndexOf(RoomTypes, (string?)_session.Room?["hostPolicy"]);
                _session.Control("hostPolicy", new JObject { ["policy"] = RoomTypes[(current + 1) % 3] });
            });
            _older = ButtonAt(_room, T("上一局", "Older"), 26, -444, 254, 50, () => SetHistory(_historyIndex + 1));
            _newer = ButtonAt(_room, T("下一局", "Newer"), 293, -444, 168, 50, () => SetHistory(_historyIndex - 1));
            _retryDraw = ButtonAt(_room, T("重试上传", "Retry upload"), 26, -444, 254, 50, _session.RetryDraw);

            _chatBox = Rect("Room chat", card, 0, 0, 680, 550);
            _chatBox.gameObject.AddComponent<Image>().color = new Color32(247, 251, 254, 255);
            _chatPageLabel = LineLabel(_chatBox, 26, -15, 270, 44, 26);
            ButtonAt(_chatBox, "<", 330, -18, 72, 40, () => { _chatPage++; _drawn = -1; });
            ButtonAt(_chatBox, ">", 414, -18, 72, 40, () => { _chatPage = Math.Max(0, _chatPage - 1); _drawn = -1; });
            ButtonAt(_chatBox, T("返回", "Back"), 500, -18, 154, 40, () => _chatBox.gameObject.SetActive(false));
            var scroll = Rect("Messages", _chatBox, 26, -73, 628, 398);
            scroll.gameObject.AddComponent<Image>().color = ButtonColor;
            scroll.gameObject.AddComponent<RectMask2D>();
            var view = scroll.gameObject.AddComponent<ScrollRect>();
            view.horizontal = false;
            view.movementType = ScrollRect.MovementType.Clamped;
            _messages = Label(scroll, string.Empty, 14, -6, 600, 384, 20);
            _messages.alignment = TextAlignmentOptions.BottomLeft;
            _messages.overflowMode = TextOverflowModes.Overflow;
            _messages.paragraphSpacing = 14;
            view.content = _messages.rectTransform;
            _draft = Field(_chatBox, T("输入消息", "Type a message"), null, 26, -490, 494, 240);
            ButtonAt(_chatBox, T("发送", "Send"), 530, -490, 124, 47, SendChat);
            _chatBox.gameObject.SetActive(false);
        }

        /// <summary>Sends plain text and clears only the acknowledged draft.</summary>
        private void SendChat()
        {
            var draft = _draft.text;
            if (!string.IsNullOrWhiteSpace(draft))
            {
                _session.Control("chat", new JObject { ["text"] = draft.Trim() }, () =>
                {
                    if (this != null && _draft.text == draft)
                    {
                        _draft.text = string.Empty;
                        _chatPage = 0;
                    }
                });
            }
        }

        /// <summary>Opens a historical round or returns to the live lobby.</summary>
        /// <param name="index">Zero for newest, negative for lobby.</param>
        private void SetHistory(int index)
        {
            _historyIndex = index;
            _page = 0;
            _drawn = -1;
        }

        /// <summary>Synchronizes optional actions with the authoritative room and player role.</summary>
        private void UpdateRoomControls()
        {
            var room = _session.Room!;
            var controls = _session.Controls;
            var history = room["history"] as JArray;
            var chat = room["chat"] as JArray;
            if (_results && _session.LastResult is { } result && (int?)result["round"] == _resultRound)
            {
                _resultSnapshot ??= result;
            }
            if (_session.Phase != "lobby" || _historyIndex >= (history?.Count ?? 0))
            {
                _historyIndex = -1;
            }
            var archive = _historyIndex >= 0;
            _historyButton.interactable = _session.Phase == "lobby" && history?.Count > 0;
            TextOf(_historyButton).text = archive ? T("大厅", "Lobby") : T("战绩", "History");
            _older.gameObject.SetActive(archive);
            _newer.gameObject.SetActive(archive);
            _older.interactable = _historyIndex + 1 < history?.Count;
            _newer.interactable = _historyIndex > 0;
            _retryDraw.gameObject.SetActive(_session.CanRetryDraw || _session.MustDeliver && !_session.Busy);
            TextOf(_retryDraw).text = _session.CanRetryDraw ? T("重试载入", "Retry loading") : T("重试上传", "Retry upload");
            var policy = (string?)room["roomType"] ?? (string?)room["hostPolicy"];
            var canChange = _session.IsHost && room["roomType"] == null;
            _policy.gameObject.SetActive(controls && !archive && !_results && !_session.Busy && _session.Phase == "lobby");
            _policy.interactable = canChange;
            TextOf(_policy).text = RoomTypeLabel(policy) + (canChange ? "   >" : "");
            var lastId = (string?)(chat?.Last as JObject)?["id"];
            if (_chatBox.gameObject.activeSelf && IsOpen)
            {
                const int pageSize = 8;
                var count = chat?.Count ?? 0;
                var pages = Math.Max(1, (count + pageSize - 1) / pageSize);
                _chatPage = Math.Min(_chatPage, pages - 1);
                _chatPageLabel.text = T("房间聊天", "Room chat") + $"   {pages - _chatPage}/{pages}";
                var end = count - _chatPage * pageSize;
                var start = Math.Max(0, end - pageSize);
                var messages = count == 0 ? T("还没有消息", "No messages yet") :
                    string.Join("\n", chat!.OfType<JObject>().Skip(start).Take(end - start)
                        .Select(item => $"{item["name"]}    {item["text"]}"));
                if (_messages.text != messages)
                {
                    _messages.text = messages;
                    var height = Mathf.Max(384, _messages.preferredHeight + 10);
                    _messages.rectTransform.sizeDelta = new Vector2(600, height);
                    _messages.rectTransform.anchoredPosition = new Vector2(14, height - 391);
                }
                _session.ReadMessage = lastId;
            }
            TextOf(_chatButton).text = T("聊天", "Chat") + (_session.ReadMessage == lastId ? "" : " •");
        }

        /// <summary>Hands the host role to the member displayed in a lobby row.</summary>
        /// <param name="index">Visible player row.</param>
        private void TransferHost(int index)
        {
            if (_session.Room?["players"] is JArray players &&
                OrderPlayers(players, false).ElementAtOrDefault(_page * _rows.Length + index)?["id"] is JValue id)
            {
                _session.Control("transferHost", new JObject { ["playerId"] = id });
            }
        }

        /// <summary>Looks up an individual vote, including a pass.</summary>
        /// <param name="id">Player identifier.</param>
        /// <returns>The vote, or null if no choice has been made.</returns>
        private JObject? Vote(string? id) => (_session.Room?["nominations"] as JArray)?.OfType<JObject>()
            .FirstOrDefault(item => (string?)item["playerId"] == id);

        /// <summary>Whether the local member has opted to pass.</summary>
        private bool Abstained => (bool?)Vote((string?)_session.Room?["you"])?["abstained"] == true;

        /// <summary>All members must be online with at least one non-empty song choice.</summary>
        private bool CanDraw => _session.Room?["players"] is JArray players &&
            players.All(p => (bool?)p["connected"] == true && Vote((string?)p["id"]) != null) &&
            players.Any(p => (bool?)Vote((string?)p["id"])?["abstained"] != true);

        /// <summary>Uses a pass vote instead of readiness in a random room.</summary>
        private void ReadyOrPass()
        {
            if (_session.RandomRoom)
            {
                _session.Control("nominate", new JObject { ["vote"] = Abstained ? "undo" : "pass" });
                return;
            }
            _session.ToggleReady();
        }

        /// <summary>Retains only pictures referenced by the current nominations or draw.</summary>
        private readonly Dictionary<string, Texture2D?> _previews = new();

        private void PrunePreviews(JArray? choices)
        {
            if (_previews.Count == 0)
            {
                return;
            }
            foreach (var key in _previews.Keys.ToArray())
            {
                if (choices?.OfType<JObject>().Any(item => (string?)item["thumbnail"] == key) == true)
                {
                    continue;
                }
                if (_previews[key] is { } texture)
                {
                    Destroy(texture);
                }
                _previews.Remove(key);
            }
        }

        /// <summary>Shares a decoded texture between the member row and the draw animation.</summary>
        private bool ShowPreview(RawImage image, JObject? choice)
        {
            var encoded = choice?["thumbnail"]?.Value<string>();
            Texture2D? picture = null;
            if (encoded is { Length: > 0 and <= 4800 } && !_previews.TryGetValue(encoded, out picture))
            {
                if (LanChartPackage.ReadThumbnail(encoded) is { } bytes)
                {
                    var texture = new Texture2D(2, 2, TextureFormat.RGB24, false);
                    if (ImageConversion.LoadImage(texture, bytes, true))
                    {
                        picture = texture;
                    }
                    else
                    {
                        Destroy(texture);
                    }
                }
                _previews[encoded] = picture;
            }
            image.texture = picture!;
            image.enabled = picture != null;
            if (picture == null)
            {
                return false;
            }
            var width = Mathf.Min(1f, (float)picture.height / picture.width);
            var height = Mathf.Min(1f, (float)picture.width / picture.height);
            image.uvRect = new Rect((1f - width) / 2, (1f - height) / 2, width, height);
            return true;
        }

        /// <summary>Shows the player's pending, passed or nominated selection.</summary>
        /// <param name="row">Lobby player label.</param>
        /// <param name="memberId">Player identifier.</param>
        private void ShowNomination(ScoreRow row, string? memberId)
        {
            var choice = Vote(memberId);
            row.Detail.color = choice == null ? WaitingColor : ReadyColor;
            var inset = ShowPreview(row.Preview!, choice) ? 72 : 7;
            Stretch(row.Name.rectTransform, 0, 0.63f, inset, 3);
            Stretch(row.Detail.rectTransform, 0, 1, inset, _session.IsHost && memberId != (string?)_session.Room?["you"] ? 184 : 7);
            row.Detail.overflowMode = TextOverflowModes.Ellipsis;
            row.Detail.text = choice == null ? T("等待选谱", "Picking") :
                (bool?)choice["abstained"] == true ? T("已弃票", "Passed") :
                $"{GameRuntime.DifficultyName((ChartLevel)((int)choice["difficulty"]! - 1))}  ·  {choice["title"]}";
        }

        /// <summary>Cycles through nominations until the server's reveal time, then shows its winner.</summary>
        private void AnimateDraw()
        {
            if (_session.Room?["draw"] is not JObject draw || draw["candidates"] is not JArray { Count: > 0 } candidates)
            {
                return;
            }
            var remaining = _session.RevealDelay;
            var frame = remaining > 0 ? (int)(remaining * 9 % candidates.Count) : -2;
            if (frame == _drawFrame)
            {
                return;
            }
            _drawFrame = frame;
            var choice = remaining > 0 ? candidates[frame] as JObject :
                candidates.OfType<JObject>().FirstOrDefault(item => JToken.DeepEquals(item["playerId"], draw["winnerId"]));
            var inset = ShowPreview(_cover, choice) ? 114 : 26;
            Stretch(_song.rectTransform, 0f, 1f, inset, 210);
            _song.text = (remaining > 0 ? T("抽签中", "Drawing") : T("已抽中", "Selected")) + "   ·   " + choice?["title"];
        }
    }
}
