using Cysharp.Threading.Tasks;
using MajdataPlay.Databases;
using MajdataPlay.IO;
using MajdataPlay.Scenes.Game;
using MajdataPlay.Scenes.List;
using Newtonsoft.Json.Linq;
using System;
using System.Globalization;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using TMPro;
using UnityEngine;
using UnityEngine.EventSystems;
using UnityEngine.InputSystem.UI;
using UnityEngine.SceneManagement;
using UnityEngine.UI;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Displays LAN controls, live scores, and the room's final ranking.</summary>
    internal sealed partial class LanRoomPanel : MonoBehaviour
    {
        /// <summary>Text color shared by room labels and controls.</summary>
        private static readonly Color Ink = new Color32(34, 56, 77, 255);
        /// <summary>The button background used throughout the panel.</summary>
        private static readonly Color ButtonColor = new Color32(222, 235, 247, 255);
        /// <summary>Colors for ready, waiting, and interrupted player statuses.</summary>
        private static readonly Color ReadyColor = new Color32(22, 112, 72, 255);
        private static readonly Color WaitingColor = new Color32(148, 75, 16, 255);
        private static readonly Color OfflineColor = new Color32(158, 55, 66, 255);
        /// <summary>The selected panel font.</summary>
        private TMP_FontAsset _font = null!;
        private Material? _roomTextMaterial;
        /// <summary>The live membership model.</summary>
        private LanRoomSession _session = null!;
        /// <summary>The scaled overlay canvas.</summary>
        private Canvas _canvas = null!;
        /// <summary>Safe area in screen coordinates.</summary>
        private RectTransform _safe = null!;
        /// <summary>The opener or live score box that captures pointers outside the dialog.</summary>
        private RectTransform _pointerRegion = null!;
        private RectTransform? _libraryActions;
        private ScoreRow[] _rows = Array.Empty<ScoreRow>();
        private LiveRow[] _liveRows = Array.Empty<LiveRow>();
        private TMP_Text _phase = null!;
        /// <summary>The track and fill shared by package uploads and downloads.</summary>
        private RectTransform _transferBar = null!, _transferFill = null!;
        /// <summary>The local return action on the results screen.</summary>
        private Action? _returnToPreparation;
        /// <summary>The last safe area used for layout.</summary>
        private Rect _liveSafe;
        /// <summary>The last shared mobile layout used to place the teammate panel.</summary>
        private int _liveLayoutVersion = -2;
        /// <summary>The modal that lists and copies addresses assigned to this device.</summary>
        private RectTransform? _addressPanel;
        /// <summary>The fullscreen shade which blocks controls behind the panel.</summary>
        private RectTransform _modal = null!;
        /// <summary>Server setup controls.</summary>
        private RectTransform _connect = null!;
        /// <summary>Controls for an active room.</summary>
        private RectTransform _room = null!;
        /// <summary>The room title and current status line.</summary>
        private TMP_Text _heading = null!, _status = null!, _song = null!;
        /// <summary>The room chart's optional thumbnail beside the song label.</summary>
        private RawImage _cover = null!;
        /// <summary>Native difficulty badge with separate difficulty and level text.</summary>
        private Image _difficultyBadge = null!;
        private Button _myLevel = null!;
        private RectTransform? _levelSheet;
        private string _sheetChart = string.Empty;
        private TMP_Text _difficultyName = null!, _difficultyLevel = null!;
        /// <summary>Fields for the provisioned server and player nickname.</summary>
        private TMP_InputField _address = null!, _name = null!, _code = null!, _password = null!;
        /// <summary>Cycles rankings when more players fit in the room than in this panel.</summary>
        private Button? _nextPage;
        private int _page;
        private Button? _cancelTransfer;
        private CanvasGroup? _scoreOpacity;
        private int _scoreMode;
        private Button[] _kick = Array.Empty<Button>();
        /// <summary>Room browser rows that fill the join code when pressed.</summary>
        private Button[] _discovered = Array.Empty<Button>();
        /// <summary>Controls that depend on the latest membership state.</summary>
        private Button _publish = null!, _ready = null!, _start = null!, _finish = null!, _return = null!;
        /// <summary>Connection actions disabled while requests are outstanding.</summary>
        private Button[] _connectionActions = Array.Empty<Button>();
        /// <summary>This panel is displaying scores over gameplay.</summary>
        private bool _gameplay;
        /// <summary>The results scene keeps its native results visible when the room panel is closed.</summary>
        private bool _results;
        /// <summary>The last revision drawn.</summary>
        private int _drawn = -1;
        /// <summary>The language of static room labels.</summary>
        private bool _chinese;

        /// <summary>Whether selection input is covered by a room dialog.</summary>
        internal bool IsOpen => !_gameplay && _modal.gameObject.activeSelf;

        /// <summary>Opens the room dialog on this device.</summary>
        internal void ShowDialog()
        {
            if (!_gameplay)
            {
                _modal.gameObject.SetActive(true);
            }
        }

        /// <summary>Creates the room browser in the song selection scene.</summary>
        /// <param name="owner">An object in the selection scene.</param>
        /// <param name="selection">Reads the currently selected chart and difficulty.</param>
        /// <returns>The selection overlay.</returns>
        internal static LanRoomPanel ForList(ListManager owner, Func<(ISongDetail? Song, ChartLevel Level)> selection)
        {
            var panel = Create(owner);
            var actions = panel.Rect("Library actions", (RectTransform)panel.transform, 0, 0, 273, 34);
            panel._libraryActions = actions;
            var all = panel.ButtonAt(actions, "All", 0, 0, 49, 34, () => owner.SelectLibraryCollection(false));
            var favorites = panel.ButtonAt(actions, panel.T("收藏", "Favorites"), 54, 0, 85, 34, () => owner.SelectLibraryCollection(true));
            var refresh = panel.ButtonAt(actions, panel.T("刷新谱面", "Refresh charts"), 144, 0, 129, 34, owner.RefreshChartLibrary);
            FitScoreLabel(TextOf(all), 18f);
            FitScoreLabel(TextOf(favorites), 18f);
            FitScoreLabel(TextOf(refresh), 18f);
            panel._songList = owner;
            panel.BuildDialog(selection);
            panel._modal.gameObject.SetActive(panel._session.Room is not null);
            return panel;
        }

        /// <summary>Shows the room's live scores and offers an explicit round exit.</summary>
        /// <param name="game">The current gameplay scene.</param>
        internal static void ForGame(GamePlayManager game)
        {
            var panel = Create(game);
            panel._gameplay = true;
            var box = panel.Rect("Live rankings", (RectTransform)panel.transform, 0, 0, 236, 302);
            panel._pointerRegion = box;
            var content = panel.Rect("Leaderboard", box, 0, 0, 236, 302);
            panel._scoreOpacity = content.gameObject.AddComponent<CanvasGroup>();
            panel._heading = panel.LineLabel(content, 3, 0, 138, 30, 17);
            panel._heading.color = Color.white;
            panel._nextPage = panel.ButtonAt(content, ">", 143, -2, 32, 26, panel.NextPage);
            FitScoreLabel(TextOf(panel._nextPage), 15);
            var visibility = panel.ButtonAt(box, panel.T("显示", "View"), 181, -2, 55, 26, panel.CycleScoreMode);
            FitScoreLabel(TextOf(visibility), 14);
            panel._liveRows = new LiveRow[4];
            for (var i = 0; i < panel._liveRows.Length; i++)
            {
                var card = panel.Rect("Player", content, 0, -35 - 59 * i, 236, 54);
                var edge = card.gameObject.AddComponent<Image>();
                var body = panel.Rect("Card", card, 2, -2, 232, 50).gameObject.AddComponent<Image>();
                body.color = new Color32(19, 35, 53, 250);
                var badge = panel.Rect("Rank", card, 8, -10, 34, 34).gameObject.AddComponent<Image>();
                var rank = panel.LineLabel(badge.rectTransform, 0, 0, 34, 34, 21);
                rank.alignment = TextAlignmentOptions.Midline;
                rank.fontStyle = FontStyles.Bold;
                var name = panel.LineLabel(card, 51, -1, 177, 25, 17);
                name.color = Color.white;
                name.overflowMode = TextOverflowModes.Ellipsis;
                var rate = panel.LineLabel(card, 51, -23, 177, 30, 23);
                rate.fontStyle = FontStyles.Bold;
                panel._liveRows[i] = new LiveRow(edge, badge, rank, name, rate);
                card.gameObject.SetActive(false);
            }
            var exit = panel.ButtonAt(box, panel.T("退出本局", "Leave round"), 0, -275, 236, 27,
                () => game.SkipTrack(quickReturn: true).Forget());
            FitScoreLabel(TextOf(exit), 16f);
        }

        /// <summary>One card follows the same player as their live place changes.</summary>
        private sealed record LiveRow(Image Edge, Image Badge, TMP_Text Rank, TMP_Text Name, TMP_Text Rate)
        {
            internal string? PlayerId;
            internal float TargetY;
        }

        private void UpdateLiveRankings()
        {
            var players = _session.Room?["players"] as JArray;
            var ranking = players == null ? Array.Empty<JObject>() : OrderPlayers(players, finishedFirst: false)
                .Where(p => (bool?)p["inRound"] != false || (bool?)p["abandoned"] == true).ToArray();
            _page %= Math.Max(1, (ranking.Length + _liveRows.Length - 1) / _liveRows.Length);
            _nextPage!.gameObject.SetActive(ranking.Length > _liveRows.Length);
            var skip = _page * _liveRows.Length;
            var visible = ranking.Skip(skip).Take(_liveRows.Length).ToArray();
            foreach (var row in _liveRows)
            {
                if (row.PlayerId != null && !visible.Any(p => (string?)p["id"] == row.PlayerId))
                {
                    row.PlayerId = null;
                    row.Edge.gameObject.SetActive(false);
                }
            }
            for (var i = 0; i < visible.Length; i++)
            {
                var member = visible[i];
                var id = (string?)member["id"];
                var row = _liveRows.FirstOrDefault(r => r.PlayerId == id) ?? _liveRows.First(r => r.PlayerId == null);
                row.TargetY = -35 - i * 59;
                if (row.PlayerId == null)
                {
                    row.PlayerId = id;
                    row.Edge.rectTransform.anchoredPosition = new Vector2(0, row.TargetY);
                    row.Edge.gameObject.SetActive(true);
                }
                var mine = id == (string?)_session.Room?["you"];
                var accent = mine ? new Color32(255, 205, 103, 255) : new Color32(114, 224, 209, 255);
                row.Edge.color = row.Badge.color = row.Rate.color = accent;
                row.Rank.text = (skip + i + 1).ToString(CultureInfo.InvariantCulture);
                row.Name.text = (string?)member["name"] ?? string.Empty;
                var score = member["gameScore"] as JObject;
                row.Rate.text = (bool?)member["abandoned"] == true ? T("未完成", "DNF") :
                    (bool?)member["connected"] == false && (bool?)member["finished"] != true ? T("连接中断", "Offline") :
                    ((double?)score?["achievement"] ?? 0d).ToString("F4", CultureInfo.InvariantCulture) + "%";
                if (mine)
                {
                    row.Edge.transform.SetAsLastSibling();
                }
            }
        }

        /// <summary>Opens room rankings over the original result screen.</summary>
        /// <param name="owner">An object in the result scene.</param>
        /// <param name="returnToPreparation">Exits these results after the local player acknowledges them.</param>
        /// <param name="exitResults">Closes these results locally after leaving the room.</param>
        /// <returns>The result overlay.</returns>
        internal static LanRoomPanel ForResult(MonoBehaviour owner, Action returnToPreparation, Action exitResults)
        {
            var panel = Create(owner);
            panel._results = true;
            panel._returnToPreparation = returnToPreparation;
            panel.BuildDialog(null, exitResults);
            return panel;
        }

        /// <summary>Creates a scene-local overlay scaled to fit phone and tablet safe areas.</summary>
        /// <param name="owner">The owning scene object.</param>
        /// <returns>The initialized canvas and panel.</returns>
        private static LanRoomPanel Create(MonoBehaviour owner)
        {
            var root = new GameObject("LAN Room Canvas", typeof(RectTransform), typeof(Canvas), typeof(GraphicRaycaster), typeof(LanRoomPanel));
            SceneManager.MoveGameObjectToScene(root, owner.gameObject.scene);
            var panel = root.GetComponent<LanRoomPanel>();
            panel._session = LanRoomSession.GetOrCreate();
            panel._chinese = MajEnv.UserSettings.Display.Language.StartsWith("zh", StringComparison.OrdinalIgnoreCase);
            var text = UnityEngine.Object.FindObjectsByType<TextMeshProUGUI>(FindObjectsInactive.Include, FindObjectsSortMode.None);
            panel._font = text.Select(item => item.font).FirstOrDefault(font => font != null &&
                font.name.Contains("SourceHan", StringComparison.OrdinalIgnoreCase)) ??
                text.Select(item => item.font).FirstOrDefault(font => font != null && font.HasCharacter('房', true)) ?? TMP_Settings.defaultFontAsset;
            panel._canvas = root.GetComponent<Canvas>();
            panel._canvas.renderMode = RenderMode.ScreenSpaceOverlay;
            panel._canvas.sortingOrder = 22;
            panel._safe = panel.Rect("Safe Area", (RectTransform)root.transform, 0, 0, 0, 0);
            panel._safe.offsetMin = panel._safe.offsetMax = Vector2.zero;
            if (EventSystem.current == null)
            {
                var events = new GameObject("LAN Pointer Events", typeof(EventSystem), typeof(InputSystemUIInputModule));
                SceneManager.MoveGameObjectToScene(events, owner.gameObject.scene);
                events.transform.SetParent(root.transform, false);
            }
            ScreenTouchMapper.OverlayCapturesPointer = panel.CapturesPointer;
            return panel;
        }

        /// <summary>Builds the overlay controls once, preserving input fields as room snapshots change.</summary>
        /// <param name="selection">The song-list selection, or null for result screens.</param>
        /// <param name="exitResults">Closes the results screen, if this panel belongs to one.</param>
        private void BuildDialog(Func<(ISongDetail? Song, ChartLevel Level)>? selection, Action? exitResults = null)
        {
            var opener = ButtonAt(_safe, T("联机", "LAN"), 0, 0, 104, 44, ShowDialog);
            var anchor = (RectTransform)opener.transform;
            _pointerRegion = anchor;
            anchor.anchorMin = anchor.anchorMax = new Vector2(1, 1);
            anchor.pivot = new Vector2(1, 1);
            anchor.anchoredPosition = new Vector2(-16, -16);
            _modal = Rect("LAN Shade", (RectTransform)transform, 0, 0, 0, 0);
            _modal.anchorMin = Vector2.zero;
            _modal.anchorMax = Vector2.one;
            _modal.offsetMin = _modal.offsetMax = Vector2.zero;
            _modal.gameObject.AddComponent<Image>().color = new Color32(10, 19, 30, 185);
            var card = Rect("LAN Card", _modal, 0, 0, 680, 590);
            card.anchorMin = card.anchorMax = card.pivot = new Vector2(0.5f, 0.5f);
            card.anchoredPosition = Vector2.zero;
            card.gameObject.AddComponent<Image>().color = new Color32(247, 251, 254, 255);
            _heading = Label(card, T("多人联机", "Multiplayer"), 26, -12, 365, 56, 30);
            _heading.rectTransform.SetSizeWithCurrentAnchors(RectTransform.Axis.Horizontal, 293f);
            FitScoreLabel(_heading, 30f);
            _heading.textWrappingMode = TextWrappingModes.NoWrap;
            _heading.overflowMode = TextOverflowModes.Overflow;
            _deviceAddress = ButtonAt(card, T("本机 IP", "Device IP"), 405, -18, 136, 40, ShowLocalAddresses);
            ButtonAt(card, T("关闭", "Close"), 554, -18, 103, 40, () => _modal.gameObject.SetActive(false));
            _transferBar = Rect("Chart transfer", card, 26, -553, 628, 5);
            _transferBar.gameObject.AddComponent<Image>().color = ButtonColor;
            _transferFill = Rect("Transferred", _transferBar, 0, 0, 0, 5);
            _transferFill.gameObject.AddComponent<Image>().color = new Color32(88, 158, 191, 255);
            _transferBar.gameObject.SetActive(false);
            _status = LineLabel(card, 26, -560, 627, 30, 19);
            _status.overflowMode = TextOverflowModes.Ellipsis;
            _status.color = new Color32(130, 57, 54, 255);
            _connect = Rect("Connect", card, 0, 0, 680, 500);
            _address = Field(_connect, T("服务器 HTTPS 地址", "Server HTTPS address"), "LanRoomAddress", 26, -77, 350, LanServerPresets.MaxAddress);
            if (string.IsNullOrWhiteSpace(_address.text) || _address.text == "https://rooms.example.org" ||
                _address.text == "https://maj.example.org")
            {
                _address.text = AdxServer;
            }
            var aliyun = ButtonAt(_connect, T("阿里云", "Aliyun"), 387, -77, 108, 47, () => SelectServer(AdxServer));
            var cloudflare = ButtonAt(_connect, "Cloudflare", 506, -77, 148, 47, () => SelectServer(MajServer));
            var selected = new Color32(149, 218, 240, 255);
            void HighlightServer(string value)
            {
                aliyun.targetGraphic.color = value == AdxServer ? selected : ButtonColor;
                cloudflare.targetGraphic.color = value == MajServer ? selected : ButtonColor;
            }
            HighlightServer(_address.text);
            _address.onValueChanged.AddListener(value =>
            {
                HighlightServer(value);
                SyncNickname();
                ResetDiscovery();
            });
            _typeButton = ButtonAt(_connect, TypeLabel(0), 26, -308, 628, 42, CycleRoomType);
            _password = Field(_connect, T("房间密码（可选）", "Room password (optional)"), null, 26, -134, 438, 48);
            _password.contentType = TMP_InputField.ContentType.Password;
            _name = Field(_connect, T("昵称", "Nickname"), "LanRoomName", 26, -191, 379, 18);
            SyncNickname();
            _code = Field(_connect, T("四位房间码", "4-digit room code"), null, 425, -191, 229, 4);
            _code.contentType = TMP_InputField.ContentType.IntegerNumber;
            _connectionActions = new[]
            {
                ButtonAt(_connect, T("查找房间", "Find rooms"), 26, -251, 196, 46, () => Connect("list")),
                ButtonAt(_connect, T("创建房间", "Create room"), 242, -251, 196, 46, () => Connect("create")),
                ButtonAt(_connect, T("加入房间", "Join room"), 458, -251, 196, 46, () => Connect("join"))
            };
            _discovered = new Button[4];
            for (var i = 0; i < _discovered.Length; i++)
            {
                var index = i;
                _discovered[i] = ButtonAt(_connect, string.Empty, 26, -357 - i * 48, 544, 42, () =>
                {
                    _code.text = (string?)_session.Rooms[_browserPage * _discovered.Length + index]["code"] ?? string.Empty;
                });
            }
            _moreRooms = ButtonAt(_connect, ">", 580, -357, 74, 186, () =>
            {
                _browserPage++;
                _drawn = -1;
            });
            _room = Rect("Room", card, 0, 0, 680, 552);
            BuildSongHeader(_room);
            _myLevel = ButtonAt(_room, T("我的难度", "My difficulty"), 190, -101, 254, 44, OpenPlaySlots);
            _phase = LineLabel(_room, 470, -64, 184, 31, 17);
            _phase.alignment = TextAlignmentOptions.Midline;
            Rect("Phase background", _room, 470, -64, 184, 31).gameObject.AddComponent<Image>().color = ButtonColor;
            _phase.transform.SetAsLastSibling();
            _rows = BuildScoreRows(_room, 4, 26, -152, 69, small: false);
            _kick = new Button[_rows.Length];
            _handoff = new Button[_rows.Length];
            for (var i = 0; i < _rows.Length; i++)
            {
                var index = i;
                _handoff[i] = ButtonAt(_rows[i].Root, T("转让", "Pass"), 451, -7, 80, 32, () => TransferHost(index));
                _kick[i] = ButtonAt(_rows[i].Root, T("移除", "Kick"), 538, -7, 80, 32, () =>
                {
                    var list = (JArray?)_session.Room?["players"];
                    var player = list is null ? null : OrderPlayers(list, finishedFirst: false)
                        .Skip(_page * _rows.Length + index).FirstOrDefault();
                    if ((string?)player?["id"] is { } id)
                    {
                        _session.Kick(id);
                    }
                });
            }
            _nextPage = ButtonAt(_room, T("下一页", "Next page"), 530, -503, 124, 46, NextPage);
            _cancelTransfer = ButtonAt(_room, T("取消传输", "Cancel transfer"), 242, -503, 219, 46, _session.CancelAction);
            _publish = ButtonAt(_room, T("使用当前选曲", "Use selected song"), 26, -444, 254, 50, () =>
            {
                if (selection is not null)
                {
                    var (song, level) = selection();
                    _session.Publish(song, level);
                }
            });
            _ready = ButtonAt(_room, T("准备", "Ready"), 293, -444, 168, 50, ReadyOrPass);
            _start = ButtonAt(_room, T("开始", "Start"), 474, -444, 180, 50, () => _session.Act(_session.RandomRoom ? "draw" : "start"));
            _return = ButtonAt(_room, T("返回准备", "Back to lobby"), 474, -444, 180, 50, () =>
            {
                if (_session.IndividualReturn)
                {
                    _returnToPreparation?.Invoke();
                }
                else
                {
                    _session.Act("again");
                }
            });
            ButtonAt(_room, T("离开房间", "Leave room"), 26, -503, 196, 46, () =>
            {
                _session.LeaveRoom();
                exitResults?.Invoke();
            });
            _finish = ButtonAt(_room, T("提前结算", "Finish round"), 242, -503, 219, 46, () => _session.Act("finish"));
            BuildRoomControls(card);
            BuildPresets(card, aliyun, cloudflare);
            if (selection != null)
            {
                BuildLibrary(card);
            }
        }

        private void LateUpdate()
        {
            var safe = Screen.safeArea;
            if (safe.width <= 0 || safe.height <= 0 || Screen.width <= 0 || Screen.height <= 0)
            {
                return;
            }
            _canvas.scaleFactor = Mathf.Min(safe.width / 730f, safe.height / 650f);
            var screen = new Vector2(Screen.width, Screen.height);
            _safe.anchorMin = safe.min / screen;
            _safe.anchorMax = safe.max / screen;
            if (_gameplay)
            {
                LayoutLiveScores(safe, screen);
                foreach (var row in _liveRows)
                {
                    var rect = row.Edge.rectTransform;
                    if (row.PlayerId != null && rect.anchoredPosition.y != row.TargetY)
                    {
                        rect.anchoredPosition = new Vector2(0, Mathf.MoveTowards(rect.anchoredPosition.y,
                            row.TargetY, Time.unscaledDeltaTime * 520f));
                    }
                }
            }
            else if (_libraryActions != null)
            {
                LayoutLibraryActions(safe, screen);
            }
            if (!_gameplay && _session.Phase == "drawing" && IsOpen)
            {
                AnimateDraw();
            }
            if (!_gameplay && _session.Download is { Fraction: null })
            {
                var start = Mathf.PingPong(Time.unscaledTime * 0.8f, 0.78f);
                Stretch(_transferFill, start, start + 0.22f, 0f, 0f);
            }
            if (_drawn == _session.Revision)
            {
                return;
            }
            _drawn = _session.Revision;
            var lobby = _session.Phase == "lobby";
            var phase = _session.Phase switch
            {
                "lobby" => T("准备中", "Lobby"),
                "drawing" => T("抽签中", "Drawing"),
                "loading" => T("等待载入", "Loading charts"),
                "scheduled" => T("同步开局中", "Synchronizing"),
                "playing" => T("游玩中", "Playing"),
                "results" => T("已结算", "Results"),
                _ => string.Empty
            };
            if (_gameplay)
            {
                _heading.text = _session.IsReconnecting ? T("重新连接中", "Reconnecting") :
                    _session.Phase == "playing" ? T("实时排名", "Rankings") + "  #" + _session.Code : phase;
                UpdateLiveRankings();
                return;
            }
            PrunePreviews(_session.Phase == "drawing" ? (_session.Room?["draw"] as JObject)?["candidates"] as JArray :
                lobby ? _session.Room?["nominations"] as JArray : null);
            var inRoom = _session.Room is not null;
            _deviceAddress.gameObject.SetActive(!_session.Controls);
            _chatButton.gameObject.SetActive(_session.Controls);
            _historyButton.gameObject.SetActive(_session.Controls && !_results);
            if (!inRoom)
            {
                _historyIndex = -1;
                _chatBox.gameObject.SetActive(false);
            }
            if (_libraryEntry != null && _libraryTab != null)
            {
                _libraryEntry.gameObject.SetActive(!inRoom);
                _libraryTab.gameObject.SetActive(!inRoom);
                _libraryEntry.interactable = _libraryTab.interactable = !_session.Busy;
            }
            _connect.gameObject.SetActive(!inRoom);
            _room.gameObject.SetActive(inRoom);
            UpdateTransferStatus();
            _heading.text = T("多人联机", "Multiplayer");
            if (!inRoom)
            {
                foreach (var button in _connectionActions)
                {
                    button.interactable = !_session.Busy;
                }
                var pages = Math.Max(1, (_session.Rooms.Count + _discovered.Length - 1) / _discovered.Length);
                _browserPage %= pages;
                _moreRooms.gameObject.SetActive(pages > 1);
                TextOf(_moreRooms).text = $"{_browserPage + 1}/{pages}\n>";
                for (var i = 0; i < _discovered.Length; i++)
                {
                    var offset = _browserPage * _discovered.Length + i;
                    var found = offset < _session.Rooms.Count;
                    _discovered[i].gameObject.SetActive(found);
                    if (found)
                    {
                        var room = _session.Rooms[offset];
                        var kind = RoomTypeLabel((string?)room["roomType"]);
                        var label = TextOf(_discovered[i]);
                        FitScoreLabel(label, 19);
                        label.overflowMode = TextOverflowModes.Ellipsis;
                        label.text = $"#{room["code"]}   {kind}   {room["host"]}   {room["song"] ?? room["title"]}   ·   {room["players"]}";
                    }
                }
                return;
            }
            UpdateRoomControls();
            var returned = (bool?)_session.Player?["returned"] == true;
            _heading.text = T("联机房间 #", "LAN room #") + _session.Code;
            var ping = _session.PingMs;
            var latency = double.IsFinite(ping) ? $" · {ping:F0} ms" : string.Empty;
            _phase.text = returned ? T("等待队友返回", "Waiting for players") : phase + latency;
            _cancelTransfer?.gameObject.SetActive(_session.IsPublishing || _session.Busy && _session.IsCloud);
            var archive = DisplayedResult;
            if (archive != null)
            {
                _phase.text = T("第 ", "Round ") + archive["round"] + T(" 局 · 结算", " · Results");
                lobby = false;
            }
            UpdateSongHeader();
            UpdateScoreRows(lobby);
            var enabled = !_session.Busy;
            var random = _session.RandomRoom;
            TextOf(_publish).text = random ? T("提名当前选曲", "Nominate song") : T("使用当前选曲", "Use selected song");
            _publish.gameObject.SetActive(lobby && (_session.IsHost || random) && !_results);
            _publish.interactable = enabled;
            _ready.gameObject.SetActive(lobby && !_results);
            _ready.interactable = _session.CanToggleReady;
            TextOf(_ready).text = _session.ReadyQueued ? T("取消排队", "Cancel queued ready") :
                !_session.IsPublishing && _session.Ready ? T("取消准备", "Unready") : T("准备", "Ready");
            if (random)
            {
                _ready.interactable = enabled;
                TextOf(_ready).text = Abstained ? T("撤销弃票", "Undo pass") : T("弃票", "Pass");
            }
            TextOf(_start).text = random ? T("开始抽签", "Draw") : T("开始", "Start");
            _start.gameObject.SetActive(lobby && _session.IsHost && !_results);
            _start.interactable = enabled && (random ? CanDraw : _session.AllReady && _session.Ready);
            var returnAllowed = _session.IndividualReturn ? _results && (!lobby || _session.Controls) && !returned :
                _session.IsHost && _session.Phase == "results";
            _return.gameObject.SetActive(returnAllowed);
            _return.interactable = enabled && (!_session.IndividualReturn || _session.CanReturn);
            _finish.gameObject.SetActive(_session.IsHost && _session.Phase == "playing" && !_results && !returned);
            _finish.interactable = enabled;
        }

        /// <summary>Shows transfers separately from packaging, verification and cache hits.</summary>
        private void UpdateTransferStatus()
        {
            _transferBar.gameObject.SetActive(_session.IsPublishing || _session.Download.HasValue);
            _status.color = _session.Busy ? Ink : OfflineColor;
            if (_session.Download is { } download)
            {
                const double mib = 1048576d;
                var fraction = download.Fraction;
                Stretch(_transferFill, 0f, fraction ?? 0f, 0f, 0f);
                var size = fraction.HasValue
                    ? $"{Math.Floor(fraction.Value * 100)}%   {download.Received / mib:F2} / {download.Total / mib:F2} MiB"
                    : $"{download.Received / mib:F2} MiB";
                _status.text = download.Complete
                    ? T("下载完成 100% · 正在校验谱面…", "Downloaded 100% · Verifying chart…")
                    : T("正在下载谱包  ", "Downloading  ") + size + $"  ·  {download.BytesPerSecond / mib:F2} MiB/s";
                return;
            }
            if (!_session.IsPublishing)
            {
                _status.text = _session.Busy ? T("处理中… ", "Working… ") + _session.Transfer : _session.Message;
                return;
            }

            var progress = _session.UploadProgress;
            Stretch(_transferFill, 0f, progress ?? 0f, 0f, 0f);
            _status.text = progress switch
            {
                null => T("正在打包或检查谱面…", "Preparing chart package…"),
                >= 1f => T("已上传 100%，正在确认谱面…", "Uploaded 100%. Confirming chart…"),
                _ => T("正在上传… ", "Uploading… ") + _session.Transfer
            };
        }

        /// <summary>Builds a cover, title and difficulty badge for the current chart.</summary>
        /// <param name="parent">The room or live scoreboard holding the chart header.</param>
        private void BuildSongHeader(RectTransform parent)
        {
            var inset = _gameplay ? 11f : 26f;
            var coverSize = _gameplay ? 32f : 76f;
            var badgeSize = _gameplay ? 35f : 51f;
            _cover = Rect("Cover", parent, inset, _gameplay ? -28f : -63f, coverSize, coverSize).gameObject.AddComponent<RawImage>();
            _cover.raycastTarget = false;
            _cover.enabled = false;
            _song = LineLabel(parent, 0f, _gameplay ? -29f : -62f, 0f, _gameplay ? 27f : 37f, _gameplay ? 16f : 24f);
            _song.fontStyle = FontStyles.Bold;
            _song.overflowMode = TextOverflowModes.Ellipsis;
            var badge = Rect("Chart difficulty", parent, inset, _gameplay ? -26f : -98f, badgeSize, badgeSize);
            _difficultyBadge = badge.gameObject.AddComponent<Image>();
            _difficultyBadge.raycastTarget = false;
            _difficultyBadge.sprite = GameRuntime.Instance.Sprite.DifficultyBadge;
            if (_gameplay)
            {
                PutRight(badge, badgeSize, 11f);
            }
            _difficultyName = LineLabel(badge, 2f, _gameplay ? -4f : -6f, badgeSize - 4f, _gameplay ? 11f : 15f, _gameplay ? 8.5f : 12f);
            _difficultyLevel = LineLabel(badge, 2f, _gameplay ? -13f : -19f, badgeSize - 4f, _gameplay ? 18f : 26f, _gameplay ? 15f : 22f);
            _difficultyName.alignment = _difficultyLevel.alignment = TextAlignmentOptions.Midline;
            _difficultyName.fontStyle = _difficultyLevel.fontStyle = FontStyles.Bold;
            badge.gameObject.SetActive(false);
        }

        private void ClosePlaySlots()
        {
            if (_levelSheet != null) Destroy(_levelSheet.gameObject);
            _levelSheet = null;
        }

        private void OpenPlaySlots()
        {
            if (!_session.CanChooseSlot || _levelSheet != null) return;
            var id = _session.ChartId;
            _sheetChart = id;
            var sheet = Rect("My difficulty", _room, 0, 0, 680, 552);
            _levelSheet = sheet;
            sheet.gameObject.AddComponent<Image>().color = new Color32(247, 251, 254, 255);
            Label(sheet, T("我的难度 · 仅本局选曲", "My difficulty · this song"), 26, -16, 495, 46, 24);
            ButtonAt(sheet, T("关闭", "Close"), 528, -16, 124, 46, ClosePlaySlots);
            var y = -77f;
            for (int value = 1; value <= 7; value++)
            {
                var slot = value;
                if (!_session.HasSlot(slot)) continue;
                var key = slot.ToString(CultureInfo.InvariantCulture);
                var label = GameRuntime.DifficultyName((ChartLevel)(slot - 1)) + "  ·  " +
                    (string?)(_session.RoomSong?["options"] as JObject)?[key];
                if (key == (string?)_session.RoomSong?["difficulty"]) label += T("   默认", "   Default");
                if (key == _session.PlaySlot) label += T("   已选", "   Selected");
                var option = ButtonAt(sheet, label, 26, y, 626, 55, () =>
                {
                    ClosePlaySlots();
                    _session.ChooseSlot(id, slot);
                });
                TextOf(option).richText = false;
                if (key == _session.PlaySlot) ((Image)option.targetGraphic).color = ReadyColor;
                y -= 65f;
            }
        }

        /// <summary>Applies the current song text, cover, and the game's existing difficulty style.</summary>
        private void UpdateSongHeader()
        {
            var archive = DisplayedResult;
            var cover = archive != null && (string?)(archive["song"] as JObject)?["id"] != (string?)_session.RoomSong?["id"]
                ? null : _session.Cover;
            _cover.uvRect = new Rect(0, 0, 1, 1);
            _cover.texture = cover!;
            _cover.enabled = cover != null;
            var inset = _gameplay ? 11f : 26f;
            var left = cover == null ? inset : inset + _cover.rectTransform.rect.width + (_gameplay ? 8f : 12f);
            var song = archive?["song"] as JObject ?? _session.RoomSong;
            _song.text = song is null ? T("等待房主选曲", "Waiting for host to select a song") : (string?)song["title"] ?? string.Empty;
            if (archive == null && _session.RandomRoom && !_gameplay)
            {
                if (_session.Phase == "drawing")
                {
                    _drawFrame = -1;
                    AnimateDraw();
                    _difficultyBadge.gameObject.SetActive(false);
                    return;
                }
                if (song == null)
                {
                    _song.text = T("随机选谱 · 全员提名或弃票", "Random · nominate a chart or pass");
                }
            }
            var slot = archive == null ? _session.PlaySlot : ((string?)song?["difficulty"] ?? string.Empty);
            if (!_gameplay)
            {
                var show = archive == null && !_session.RandomRoom && _session.Phase == "lobby" &&
                    song?["options"] is JObject options && options.Count > 1;
                _myLevel.gameObject.SetActive(show);
                _myLevel.interactable = _session.CanChooseSlot;
                TextOf(_myLevel).text = _session.Ready ? T("取消准备后可切换", "Unready to change") : T("我的难度 · 切换", "My difficulty");
                if (_levelSheet != null && (!show || !_session.CanChooseSlot || _sheetChart != _session.ChartId))
                    ClosePlaySlots();
            }
            var colors = GameRuntime.Instance.DifficultyColors;
            var validDifficulty = int.TryParse(slot, NumberStyles.None, CultureInfo.InvariantCulture, out var number) &&
                number > 0 && number <= colors.Length;
            Stretch(_song.rectTransform, 0f, 1f, left, _gameplay ? (validDifficulty ? 53f : 11f) : 210f);
            _difficultyBadge.gameObject.SetActive(validDifficulty);
            if (!validDifficulty)
            {
                return;
            }
            if (!_gameplay)
            {
                var badge = _difficultyBadge.rectTransform;
                badge.anchoredPosition = new Vector2(left, badge.anchoredPosition.y);
            }
            var color = colors[number - 1];
            _difficultyBadge.color = color;
            var linear = color.linear;
            var luminance = 0.2126f * linear.r + 0.7152f * linear.g + 0.0722f * linear.b;
            _difficultyName.color = _difficultyLevel.color = luminance > 0.42f ? Ink : Color.white;
            _difficultyName.text = GameRuntime.DifficultyName((ChartLevel)(number - 1));
            var level = (string?)(song?["options"] as JObject)?[slot];
            _difficultyLevel.text = string.IsNullOrWhiteSpace(level) ? "–" : level!;
        }

        /// <summary>Fits the entire live list outside the playfield, including the leave button.</summary>
        private void LayoutLiveScores(Rect safe, Vector2 screen)
        {
            var provider = Majdata<ScreenPosCanvasLayoutProvider>.Instance;
            var version = provider != null && provider.HasLayout ? provider.Version : -1;
            if (safe == _liveSafe && version == _liveLayoutVersion)
            {
                return;
            }
            _liveSafe = safe;
            _liveLayoutVersion = version;
            var scale = _canvas.scaleFactor;
            var width = 236f * scale;
            var room = new Rect(safe.xMax - width - 12 * scale, safe.yMin + 12 * scale, width, 145f * scale);
            if (provider != null && provider.HasLayout)
            {
                var layout = provider.Layout;
                var pixels = screen.y / layout.CanvasSize.y;
                if (layout.RightLandscapeSidebar is Rect rail)
                {
                    room = new Rect(screen.x / 2f + rail.xMin * pixels, rail.yMin * pixels,
                        rail.width * pixels, rail.height * pixels - screen.y * 0.085f);
                }
                else if (Application.isMobilePlatform && MajEnv.UserSettings.Display.LayoutMode == Settings.DisplayLayout.Cabinet)
                {
                    var gap = layout.SubCover;
                    var side = safe.xMax - screen.x / 2f - gap.width * pixels / 2f - 24f * scale;
                    room = side >= width
                        ? new Rect(safe.xMax - width - 12 * scale, safe.yMin, width, safe.height * 0.9f)
                        : new Rect(screen.x / 2f - gap.width * pixels / 2f, gap.yMin * pixels,
                            gap.width * pixels, gap.height * pixels);
                }
            }
            var fit = Mathf.Max(0.01f, Mathf.Min(room.width / 236f, room.height / 302f));
            _pointerRegion.anchorMin = _pointerRegion.anchorMax = _pointerRegion.pivot = Vector2.zero;
            _pointerRegion.anchoredPosition = new Vector2(room.center.x - 118f * fit, room.yMax - 302f * fit) / scale;
            _pointerRegion.localScale = new Vector3(fit / scale, fit / scale, 1f);
        }

        private void LayoutLibraryActions(Rect safe, Vector2 screen)
        {
            var actions = _libraryActions!;
            var provider = Majdata<ScreenPosCanvasLayoutProvider>.Instance;
            var scale = _canvas.scaleFactor;
            var left = safe.xMin + 12f * scale;
            var top = safe.yMax - 12f * scale;
            var fit = 1f;
            if (provider != null && provider.HasLayout && provider.Layout.LandscapeSidebar is Rect sidebar)
            {
                var pixelsPerUnit = screen.y / provider.Layout.CanvasSize.y;
                var cardHeight = Mathf.Min(sidebar.width * 620f / 1040f, sidebar.height);
                var cardBottom = Mathf.Clamp(provider.Layout.SubDisplayPosition.y,
                    sidebar.yMin + cardHeight / 2f, sidebar.yMax - cardHeight / 2f) - cardHeight / 2f;
                left = screen.x / 2f + sidebar.xMin * pixelsPerUnit;
                top = (cardBottom - 8f) * pixelsPerUnit;
                fit = Mathf.Min(1f, sidebar.width * pixelsPerUnit / (actions.sizeDelta.x * scale));
            }
            else if (provider != null && provider.HasLayout && Application.isMobilePlatform &&
                MajEnv.UserSettings.Display.LayoutMode == Settings.DisplayLayout.Cabinet &&
                screen.x / 2f - provider.Layout.SubCover.width * screen.y / provider.Layout.CanvasSize.y / 2f < left + actions.sizeDelta.x * scale)
            {
                top = provider.Layout.SubCover.center.y * screen.y / provider.Layout.CanvasSize.y + actions.sizeDelta.y * scale / 2f;
                left = (screen.x - actions.sizeDelta.x * scale) / 2f;
            }
            actions.anchorMin = actions.anchorMax = Vector2.zero;
            actions.pivot = Vector2.up;
            actions.localScale = new Vector3(fit, fit, 1f);
            actions.anchoredPosition = new Vector2(left, top) / scale;
        }

        /// <summary>Shows this device's assigned addresses and offers a copy action per address.</summary>
        private void ShowLocalAddresses()
        {
            if (_addressPanel != null)
            {
                Destroy(_addressPanel.gameObject);
            }
            var overlay = Rect("Local Addresses", _modal, 0, 0, 0, 0);
            overlay.anchorMin = Vector2.zero;
            overlay.anchorMax = Vector2.one;
            overlay.offsetMin = overlay.offsetMax = Vector2.zero;
            overlay.gameObject.AddComponent<Image>().color = new Color32(10, 19, 30, 170);
            _addressPanel = overlay;
            var panel = Rect("Device IP", overlay, 0, 0, 556, 430);
            panel.anchorMin = panel.anchorMax = panel.pivot = new Vector2(0.5f, 0.5f);
            panel.anchoredPosition = Vector2.zero;
            panel.gameObject.AddComponent<Image>().color = new Color32(247, 251, 254, 255);
            var title = Label(panel, T("本机 IP", "Device IP"), 25, -12, 352, 55, 28);
            title.overflowMode = TextOverflowModes.Overflow;
            ButtonAt(panel, T("关闭", "Close"), 433, -20, 100, 39, () => overlay.gameObject.SetActive(false));
            var addresses = ReadLocalAddresses();
            if (addresses.Length == 0)
            {
                Label(panel, T("未找到可用的局域网地址", "No local network addresses found"), 25, -83, 505, 49, 22);
                return;
            }
            var status = Label(panel, string.Empty, 25, -375, 505, 43, 20);
            for (var i = 0; i < Math.Min(5, addresses.Length); i++)
            {
                var address = addresses[i];
                var y = -75 - i * 57;
                var ip = Label(panel, address, 27, y, 365, 45, 24);
                ip.alignment = TextAlignmentOptions.MidlineLeft;
                ButtonAt(panel, T("复制", "Copy"), 405, y, 128, 45, () =>
                {
                    GUIUtility.systemCopyBuffer = address;
                    status.text = T("已复制 ", "Copied ") + address;
                });
            }
        }

        /// <summary>Reads assigned IPv4 addresses without contacting an external service.</summary>
        /// <returns>The distinct, routable local IPv4 addresses.</returns>
        private static string[] ReadLocalAddresses()
        {
            try
            {
                var addresses = NetworkInterface.GetAllNetworkInterfaces()
                    .Where(adapter => adapter.OperationalStatus is not (OperationalStatus.Down or OperationalStatus.NotPresent))
                    .SelectMany(adapter => adapter.GetIPProperties().UnicastAddresses)
                    .Select(address => address.Address)
                    .Where(address => address.AddressFamily == AddressFamily.InterNetwork &&
                        !IPAddress.IsLoopback(address) && !IPAddress.Any.Equals(address))
                    .Select(address => address.ToString()).Distinct().OrderBy(address => address, StringComparer.Ordinal).ToArray();
                if (addresses.Length != 0)
                {
                    return addresses;
                }
            }
            catch (Exception error) when (error is NetworkInformationException or NotSupportedException or SocketException)
            {
            }
#if UNITY_ANDROID && !UNITY_EDITOR
            try
            {
                var addresses = new System.Collections.Generic.SortedSet<string>(StringComparer.Ordinal);
                using var network = new AndroidJavaClass("java.net.NetworkInterface");
                using var interfaces = network.CallStatic<AndroidJavaObject>("getNetworkInterfaces");
                while (interfaces?.Call<bool>("hasMoreElements") == true)
                {
                    using var adapter = interfaces.Call<AndroidJavaObject>("nextElement");
                    using var local = adapter.Call<AndroidJavaObject>("getInetAddresses");
                    while (local.Call<bool>("hasMoreElements"))
                    {
                        using var item = local.Call<AndroidJavaObject>("nextElement");
                        if (IPAddress.TryParse(item.Call<string>("getHostAddress"), out var ip) &&
                            ip.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ip))
                        {
                            addresses.Add(ip.ToString());
                        }
                    }
                }
                return addresses.ToArray();
            }
            catch (AndroidJavaException)
            {
            }
#endif
            return Array.Empty<string>();
        }

        private void OnDestroy()
        {
            _libraryWork?.Cancel();
            ClearCovers();
            if (_roomTextMaterial != null) Destroy(_roomTextMaterial);
            PrunePreviews(null);
            if (ScreenTouchMapper.OverlayCapturesPointer == CapturesPointer)
            {
                ScreenTouchMapper.OverlayCapturesPointer = null;
            }
        }

        /// <summary>Prevents HUD taps and modal gestures from also acting on the game controls.</summary>
        /// <param name="position">The point in screen pixels.</param>
        /// <returns>Whether the overlay owns the pointer.</returns>
        private bool CapturesPointer(Vector2 position)
        {
            return (!_gameplay && _modal != null && IsOpen) ||
                (_libraryEntry != null && _libraryEntry.gameObject.activeInHierarchy &&
                 RectTransformUtility.RectangleContainsScreenPoint((RectTransform)_libraryEntry.transform, position)) ||
                (_libraryActions != null && RectTransformUtility.RectangleContainsScreenPoint(_libraryActions, position)) ||
                (_pointerRegion != null && RectTransformUtility.RectangleContainsScreenPoint(_pointerRegion, position));
        }

        /// <summary>Builds member rows for the lobby and results.</summary>
        /// <param name="parent">Room panel.</param>
        /// <param name="count">The number of rows that can appear.</param>
        /// <param name="inset">The width padding on each side.</param>
        /// <param name="top">The first row's vertical position.</param>
        /// <param name="height">The space allocated per row.</param>
        /// <param name="small">Whether to use the compact landscape sidebar sizes.</param>
        /// <returns>The instantiated cards.</returns>
        private ScoreRow[] BuildScoreRows(RectTransform parent, int count, float inset, float top, float height, bool small)
        {
            var rows = new ScoreRow[count];
            Color[] colors = { new Color32(216, 141, 8, 255), new Color32(221, 110, 12, 255),
                new Color32(201, 58, 128, 255), new Color32(60, 142, 97, 255), new Color32(199, 62, 69, 255) };
            for (var i = 0; i < count; i++)
            {
                var row = Rect("Player", parent, inset, top - height * i, 0, height - 3);
                Stretch(row, 0, 1, inset, inset);
                var background = row.gameObject.AddComponent<Image>();
                background.color = i % 2 == 0 ? new Color32(228, 239, 249, 255) : new Color32(237, 245, 251, 255);
                var name = LineLabel(row, 6, -1, 0, small ? 18 : 22, small ? 16 : 20);
                Stretch(name.rectTransform, 0, 0.63f, 7, 3);
                name.fontStyle = FontStyles.Bold;
                name.overflowMode = TextOverflowModes.Ellipsis;
                var score = LineLabel(row, 0, -1, 0, small ? 18 : 22, small ? 17 : 20);
                Stretch(score.rectTransform, .63f, 1f, 0, 7);
                score.fontStyle = FontStyles.Bold;
                score.alignment = TextAlignmentOptions.MidlineRight;
                score.fontStyle = FontStyles.Bold;
                var detail = LineLabel(row, 7, small ? -16 : -21, 0, 18, small ? 12 : 16);
                Stretch(detail.rectTransform, 0, 1, 7, 7);
                var barY = small ? -31 : -41;
                var bar = Rect("Judgment mix", row, 7, barY, 0, 2);
                Stretch(bar, 0, 1, 7, 7);
                bar.gameObject.AddComponent<Image>().color = ButtonColor;
                var values = new TMP_Text[FullGrades.Length];
                var segments = new RectTransform[FullGrades.Length];
                for (var grade = 0; grade < FullGrades.Length; grade++)
                {
                    var segment = Rect("Judgment", bar, 0, 0, 0, 2);
                    segment.gameObject.AddComponent<Image>().color = colors[grade];
                    segments[grade] = segment;
                    var label = LineLabel(row, 0, small ? -34 : -45, 0, small ? 17 : 19, 14);
                    Stretch(label.rectTransform, grade / 5f, (grade + 1) / 5f, 2, 2);
                    label.color = colors[grade];
                    label.alignment = TextAlignmentOptions.Midline;
                    if (small)
                    {
                        label.fontStyle = FontStyles.Bold;
                    }
                    values[grade] = label;
                }
                var preview = Rect("Nomination cover", row, 7, -5, 56, 56).gameObject.AddComponent<RawImage>();
                preview.raycastTarget = false;
                preview.enabled = false;
                rows[i] = new ScoreRow(row, name, score, detail, bar, values, segments, preview);
            }
            return rows;
        }

        /// <summary>Updates only the cached labels and colored segments whenever a room snapshot changes.</summary>
        /// <param name="lobby">Whether each player row displays readiness instead of scores.</param>
        private void UpdateScoreRows(bool lobby)
        {
            var archive = DisplayedResult;
            var players = archive?["players"] as JArray ?? _session.Room?["players"] as JArray;
            var you = (string?)_session.Room?["you"];
            var host = archive == null ? (string?)_session.Room?["host"] : null;
            var ranking = players is null ? Array.Empty<JObject>() : OrderPlayers(players, archive != null || _session.Phase == "results").ToArray();
            var available = ranking.Length;
            var pageSize = Math.Max(1, _rows.Length);
            _page = available == 0 ? 0 : _page % ((available + pageSize - 1) / pageSize);
            _nextPage?.gameObject.SetActive(available > pageSize);
            var skip = _page * pageSize;
            var index = 0;
            var place = 0;
            double previousAccuracy = double.NaN;
            long previousDx = -1;
            var ranked = 0;
            foreach (var player in ranking)
            {
                var name = (string?)player["name"] ?? string.Empty;
                var memberId = (string?)player["id"];
                var score = player["gameScore"] as JObject;
                var accuracy = (double?)score?["achievement"] ?? 0d;
                var dx = (long?)score?["dxScore"] ?? 0;
                var abandoned = (bool?)player["abandoned"] == true;
                if (!lobby && score is not null && !abandoned)
                {
                    ranked++;
                    if (accuracy != previousAccuracy || dx != previousDx)
                    {
                        place = ranked;
                        previousAccuracy = accuracy;
                        previousDx = dx;
                    }
                    name = $"#{place} {name}";
                }
                if (skip > 0)
                {
                    skip--;
                    continue;
                }
                if (index >= _rows.Length)
                {
                    break;
                }
                var row = _rows[index++];
                row.Root.gameObject.SetActive(true);
                row.Name.text = memberId == host ? name + T("（房主）", " (host)") : name;
                row.Score.text = lobby || score is null || abandoned ? string.Empty : accuracy.ToString("F4", CultureInfo.InvariantCulture) + "%";
                var receiving = lobby && memberId == you && _session.Download.HasValue;
                var offline = (bool?)player["connected"] == false;
                var ready = (bool?)player["ready"] == true && !(memberId == you && _session.IsPublishing);
                var queued = memberId == you && _session.ReadyQueued;
                if (!_gameplay)
                {
                    row.Preview.enabled = false;
                    row.Preview.texture = null!;
                    Stretch(row.Name.rectTransform, 0, 0.63f, 7, 3);
                    // Mixed CJK and Latin fallback glyphs need a full line of vertical space.
                    row.Detail.rectTransform.SetSizeWithCurrentAnchors(RectTransform.Axis.Vertical, lobby ? 34f : 18f);
                    row.Detail.overflowMode = TextOverflowModes.Overflow;
                    Stretch(row.Detail.rectTransform, 0, 1, 7, 7);
                }
                row.Detail.color = abandoned || offline && (bool?)player["finished"] != true ? OfflineColor :
                    lobby ? (ready && !queued ? ReadyColor : WaitingColor) : Ink;
                row.Detail.text = abandoned ? T("未完成", "DNF") : offline && (bool?)player["finished"] != true ? T("连接中断", "Disconnected") :
                    receiving ? T("下载中", "Downloading") :
                    lobby ? (queued ? T("传完后自动准备", "Ready after upload") : ready ? T("已准备", "Ready") : T("未准备", "Not ready")) :
                    score is null ?
                    ((bool?)player["loaded"] == true ? T("已载入", "Loaded") : "—") : ScoreDetails(score);
                if (_kick.Length > 0)
                {
                    var manage = lobby && !_results && _session.IsCloud && _session.IsHost && memberId != you;
                    _kick[index - 1].gameObject.SetActive(manage);
                    _handoff[index - 1].gameObject.SetActive(manage && _session.Controls && !offline);
                    if (lobby && _session.RandomRoom && !offline)
                    {
                        ShowNomination(row, memberId);
                    }
                }
                UpdateJudgments(row, lobby || abandoned ? null : score, numbersOnly: false);
            }
            for (; index < _rows.Length; index++)
            {
                _rows[index].Root.gameObject.SetActive(false);
            }
        }

        /// <summary>Summarizes combo, DX score and full-combo status.</summary>
        /// <param name="score">The valid score snapshot.</param>
        /// <returns>The displayed score details.</returns>
        private string ScoreDetails(JObject score)
        {
            var combo = (long?)score["combo"] ?? 0;
            var miss = (long?)score["miss"] ?? 0;
            var status = miss > 0 ? (_gameplay ? string.Empty : $"MISS × {miss}") : (bool?)score["ap"] == true && combo > 0 ? "AP" :
                ((bool?)score["fc"] ?? (combo > 0)) && combo > 0 ? "FC" : string.Empty;
            var maxCombo = (long?)score["maxCombo"] ?? combo;
            var fast = (long?)score["fast"] ?? 0;
            var late = (long?)score["late"] ?? 0;
            return $"{combo}/{maxCombo} COMBO · {(long?)score["dxScore"] ?? 0} DX · F{fast}/L{late} {status}";
        }

        /// <summary>Updates judgment counts and their proportions of all judgments recorded for the chart.</summary>
        /// <param name="row">The existing row for the player.</param>
        /// <param name="score">The valid score snapshot, or null while waiting.</param>
        /// <param name="numbersOnly">Whether to show only the colored judgment counts.</param>
        private static void UpdateJudgments(ScoreRow row, JObject? score, bool numbersOnly)
        {
            row.Bar.gameObject.SetActive(score is not null);
            var counts = new[] { (long?)score?["critical"] ?? 0, (long?)score?["perfect"] ?? 0,
                (long?)score?["great"] ?? 0, (long?)score?["good"] ?? 0, (long?)score?["miss"] ?? 0 };
            var total = Math.Max(1L, counts.Sum());
            long start = 0;
            for (var i = 0; i < counts.Length; i++)
            {
                row.Grades[i].text = score is null ? string.Empty : numbersOnly ? counts[i].ToString(CultureInfo.InvariantCulture) :
                    $"{FullGrades[i]} {counts[i]}";
                Stretch(row.Segments[i], (float)start / total, (float)(start + counts[i]) / total, 0f, 0f);
                start += counts[i];
            }
        }

        /// <summary>Judgment names shown on the full scoreboard.</summary>
        private static readonly string[] FullGrades = { "CRITICAL", "PERFECT", "GREAT", "GOOD", "MISS" };

        /// <summary>Widgets belonging to one reusable score row.</summary>
        private sealed record ScoreRow(RectTransform Root, TMP_Text Name, TMP_Text Score, TMP_Text Detail,
            RectTransform Bar, TMP_Text[] Grades, RectTransform[] Segments, RawImage Preview);

        /// <summary>Stretches a horizontal span without changing its top edge or height.</summary>
        /// <param name="rect">The widget being fitted.</param>
        /// <param name="min">The left anchor as a fraction of its parent.</param>
        /// <param name="max">The right anchor as a fraction of its parent.</param>
        /// <param name="left">The inside offset at the left anchor.</param>
        /// <param name="right">The inside offset at the right anchor.</param>
        private static void Stretch(RectTransform rect, float min, float max, float left, float right)
        {
            var lower = rect.offsetMin;
            var upper = rect.offsetMax;
            rect.anchorMin = new Vector2(min, 1);
            rect.anchorMax = new Vector2(max, 1);
            rect.offsetMin = new Vector2(left, lower.y);
            rect.offsetMax = new Vector2(-right, upper.y);
        }

        /// <summary>Puts a fixed-width label against the top-right of its parent.</summary>
        /// <param name="rect">The label rectangle.</param>
        /// <param name="width">The desired label width.</param>
        /// <param name="inset">The spacing inside the right edge.</param>
        private static void PutRight(RectTransform rect, float width, float inset)
        {
            Stretch(rect, 1f, 1f, -width - inset, inset);
        }

        /// <summary>Orders completed scores first, including room members whose score is still JSON null.</summary>
        /// <param name="players">The player entries in the latest room snapshot.</param>
        /// <param name="finishedFirst">Whether to prioritize completed rounds over live scores.</param>
        /// <returns>The players ordered by completion, achievement and DX score.</returns>
        internal static System.Collections.Generic.IEnumerable<JObject> OrderPlayers(JArray players, bool finishedFirst = true)
        {
            return players.OfType<JObject>()
                .OrderBy(player => (bool?)player["abandoned"] == true)
                .ThenByDescending(player => finishedFirst && (bool?)player["finished"] == true)
                .ThenByDescending(player => (double?)(player["gameScore"] as JObject)?["achievement"] ?? 0)
                .ThenByDescending(player => (long?)(player["gameScore"] as JObject)?["dxScore"] ?? 0);
        }

        /// <summary>Moves to the next page of players.</summary>
        private void NextPage()
        {
            _page++;
            _drawn = -1;
        }

        /// <summary>Cycles through opaque, translucent and hidden live scores.</summary>
        private void CycleScoreMode()
        {
            if (_scoreOpacity is not null)
            {
                _scoreMode = (_scoreMode + 1) % 3;
                _scoreOpacity.alpha = _scoreMode == 0 ? 1f : _scoreMode == 1 ? 0.55f : 0f;
                _scoreOpacity.blocksRaycasts = _scoreMode != 2;
            }
        }

        private string? _guestNickname;

        private void SyncNickname()
        {
            if (_name == null || _address == null) return;
            if (!_name.readOnly) _guestNickname = _name.text;
            LanLibraryClient? user = null;
            try { Libraries.TryGetValue(new LanLibraryClient(_address.text, AdxServer, MajServer).Origin, out user); }
            catch (ArgumentException) { }
            _name.readOnly = user?.SignedIn == true;
            _name.SetTextWithoutNotify(_name.readOnly ? user!.PlayerName : _guestNickname ?? "");
        }

        /// <summary>Submits the current server settings and membership fields.</summary>
        /// <param name="action">The room browser action.</param>
        private void Connect(string action)
        {
            _browserPage = 0;
            SyncNickname();
            _session.Connect(_address.text, _name.text, _code.text, action, _password.text, RoomTypes[_roomType], !_name.readOnly);
        }

        /// <summary>Chooses Chinese or English for the current player.</summary>
        /// <param name="chinese">The Chinese room label.</param>
        /// <param name="english">The English room label.</param>
        /// <returns>The displayed label.</returns>
        private string T(string chinese, string english)
        {
            return _chinese ? chinese : english;
        }

        /// <summary>Creates a rectangular element using top-left layout coordinates.</summary>
        private RectTransform Rect(string name, RectTransform parent, float x, float y, float width, float height)
        {
            var rect = new GameObject(name, typeof(RectTransform)).GetComponent<RectTransform>();
            rect.SetParent(parent, false);
            rect.anchorMin = rect.anchorMax = rect.pivot = new Vector2(0, 1);
            rect.anchoredPosition = new Vector2(x, y);
            rect.sizeDelta = new Vector2(width, height);
            return rect;
        }

        /// <summary>Creates a bounded label that displays room-provided text literally.</summary>
        private TextMeshProUGUI Label(RectTransform parent, string text, float x, float y, float width, float height, float size)
        {
            var label = Rect("Text", parent, x, y, width, height).gameObject.AddComponent<TextMeshProUGUI>();
            label.font = _font;
            if (_roomTextMaterial == null && label.fontSharedMaterial != null)
            {
                var plain = new Material(label.fontSharedMaterial)
                    { name = "Room text", hideFlags = HideFlags.DontSave };
                if (plain.HasProperty("_OutlineWidth")) plain.SetFloat("_OutlineWidth", 0);
                if (plain.HasProperty("_OutlineSoftness")) plain.SetFloat("_OutlineSoftness", 0);
                if (plain.HasProperty("_FaceDilate")) plain.SetFloat("_FaceDilate", 0);
                if (plain.HasProperty("_OutlineColor")) plain.SetColor("_OutlineColor", Color.clear);
                plain.DisableKeyword("OUTLINE_ON");
                plain.DisableKeyword("UNDERLAY_ON");
                plain.DisableKeyword("UNDERLAY_INNER");
                plain.DisableKeyword("GLOW_ON");
                _roomTextMaterial = plain;
            }
            if (_roomTextMaterial != null) label.fontSharedMaterial = _roomTextMaterial;
            label.fontSize = size;
            label.color = Ink;
            label.richText = false;
            label.raycastTarget = false;
            label.overflowMode = TextOverflowModes.Ellipsis;
            label.text = text;
            return label;
        }

        /// <summary>Fits a scoreboard label into one line, including fallback glyphs with taller font metrics.</summary>
        /// <param name="parent">The containing scoreboard widget.</param>
        /// <param name="x">The horizontal offset from the left edge.</param>
        /// <param name="y">The vertical offset from the top edge.</param>
        /// <param name="width">The initial label width.</param>
        /// <param name="height">The label height.</param>
        /// <param name="size">The preferred font size.</param>
        /// <returns>The fitted single-line label.</returns>
        private TextMeshProUGUI LineLabel(RectTransform parent, float x, float y, float width, float height, float size)
        {
            var label = Label(parent, string.Empty, x, y, width, height, size);
            FitScoreLabel(label, size);
            label.alignment = TextAlignmentOptions.MidlineLeft;
            return label;
        }

        /// <summary>Fits a line within its current scoreboard rectangle.</summary>
        /// <param name="label">The label to fit.</param>
        /// <param name="size">The preferred font size.</param>
        private static void FitScoreLabel(TMP_Text label, float size)
        {
            label.textWrappingMode = TextWrappingModes.NoWrap;
            label.enableAutoSizing = true;
            label.fontSizeMin = size * 0.72f;
            label.fontSizeMax = size;
            label.overflowMode = TextOverflowModes.Overflow;
        }

        /// <summary>Creates a button and binds a local action.</summary>
        private Button ButtonAt(RectTransform parent, string text, float x, float y, float width, float height, Action action)
        {
            var rect = Rect(text, parent, x, y, width, height);
            var image = rect.gameObject.AddComponent<Image>();
            image.color = ButtonColor;
            var button = rect.gameObject.AddComponent<Button>();
            button.targetGraphic = image;
            button.onClick.AddListener(() => action());
            var label = Label(rect, text, 8, 0, width - 16, height, 20);
            label.alignment = TextAlignmentOptions.Center;
            return button;
        }

        /// <summary>Returns the editable label of a button created by this panel.</summary>
        private static TMP_Text TextOf(Button button)
        {
            return button.GetComponentInChildren<TMP_Text>(true);
        }

        /// <summary>Creates a single-line mobile input with its configured default value.</summary>
        private TMP_InputField Field(RectTransform parent, string hint, string? preference, float x, float y, float width, int limit)
        {
            var rect = Rect(hint, parent, x, y, width, 47);
            var image = rect.gameObject.AddComponent<Image>();
            image.color = ButtonColor;
            var input = rect.gameObject.AddComponent<TMP_InputField>();
            input.targetGraphic = image;
            var viewport = Rect("Input Viewport", rect, 11, 0, width - 22, 47);
            viewport.gameObject.AddComponent<RectMask2D>();
            input.textViewport = viewport;
            var text = Label(viewport, string.Empty, 0, 0, width - 22, 47, 21);
            var placeholder = Label(viewport, hint, 0, 0, width - 22, 47, 21);
            text.alignment = placeholder.alignment = TextAlignmentOptions.MidlineLeft;
            text.textWrappingMode = placeholder.textWrappingMode = TextWrappingModes.NoWrap;
            placeholder.color = new Color32(72, 99, 123, 255);
            input.textComponent = text;
            input.placeholder = placeholder;
            input.richText = false;
            input.characterLimit = limit;
            input.text = preference is null ? string.Empty : PlayerPrefs.GetString(preference);
            return input;
        }
    }
}
