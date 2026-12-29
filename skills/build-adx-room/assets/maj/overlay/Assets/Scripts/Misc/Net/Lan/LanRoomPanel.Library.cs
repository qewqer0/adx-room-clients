using Cysharp.Threading.Tasks;
using MajdataPlay.Scenes.List;
using Newtonsoft.Json.Linq;
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using TMPro;
using UnityEngine;
using UnityEngine.UI;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Online catalog reached from song selection without requiring a room identity.</summary>
    internal sealed partial class LanRoomPanel
    {
        private enum AccountPage { Login, Register, Change, Rename }
        private static readonly Dictionary<string, LanLibraryClient> Libraries = new(StringComparer.OrdinalIgnoreCase);
        private readonly Color _catalogAccent = new Color32(25, 102, 143, 255);
        private LanLibraryClient _library = null!;
        private ListManager _songList = null!;
        private Button? _libraryEntry;
        private Button? _libraryTab;
        private RectTransform _catalog = null!, _authPane = null!, _songsPane = null!, _browsePane = null!;
        private TMP_Text _serverName = null!, _notice = null!, _userLabel = null!, _pageLabel = null!, _empty = null!;
        private TMP_Text _authTitle = null!, _authHint = null!;
        private TMP_InputField _userBox = null!, _currentBox = null!, _newBox = null!, _repeatBox = null!;
        private TMP_InputField _keyword = null!, _levelFilter = null!;
        private Button _submit = null!, _alternate = null!, _exitCatalog = null!;
        private Button _previous = null!, _next = null!;
        private TMP_Text _catalogCount = null!;
        private CanvasGroup _inputs = null!;
        private AccountPage _accountPage;
        private CancellationTokenSource? _libraryWork, _coverWork;
        private bool _refreshSongs, _fromList;
        private string _term = "", _level = "";
        private JObject? _currentCatalog;
        private int _libraryPage;
        private readonly List<LibraryRow> _catalogRows = new();
        private sealed record LibraryRow(RectTransform Box, TMP_Text Title, TMP_Text Details, RawImage Cover, Button Download)
        {
            internal JObject? Item;
        }

        /// <summary>Clears session memory on a new player lifetime, including Editor domain reuse.</summary>
        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.SubsystemRegistration)]
        private static void ClearLibrarySessions()
        {
            Libraries.Clear();
        }

        /// <summary>Adds a direct list shortcut and a second entry next to the selected room server.</summary>
        private void BuildLibrary(RectTransform card)
        {
            _libraryEntry = ButtonAt(_safe, T("谱库", "Charts"), 0, 0, 104, 44, () => OpenLibrary(true));
            var anchor = (RectTransform)_libraryEntry.transform;
            anchor.anchorMin = anchor.anchorMax = anchor.pivot = Vector2.one;
            anchor.anchoredPosition = new Vector2(-128, -16);
            Accent(_libraryEntry);
            _libraryTab = ButtonAt(card, T("谱库", "Charts"), 281, -18, 111, 40, () => OpenLibrary(false));
            Accent(_libraryTab);
            _catalog = Rect("Online library", card, 0, 0, 680, 590);
            _catalog.gameObject.AddComponent<Image>().color = new Color32(246, 250, 254, 255);
            var block = Rect("Catalog controls", _catalog, 0, 0, 680, 534);
            _inputs = block.gameObject.AddComponent<CanvasGroup>();
            var title = LineLabel(block, 24, -10, 164, 52, 30);
            title.text = T("在线谱库", "Library");
            _serverName = LineLabel(block, 195, -16, 301, 41, 18);
            _serverName.color = _catalogAccent;
            _serverName.overflowMode = TextOverflowModes.Ellipsis;
            _exitCatalog = ButtonAt(_catalog, T("返回", "Back"), 514, -14, 142, 43, CloseLibrary);
            _notice = Label(_catalog, "", 24, -535, 632, 49, 18);
            _notice.alignment = TextAlignmentOptions.MidlineLeft;
            _notice.enableAutoSizing = true;
            _notice.fontSizeMin = 15;
            _notice.fontSizeMax = 18;
            _authPane = Rect("Library account", block, 0, 0, 680, 530);
            _authTitle = LineLabel(_authPane, 66, -84, 548, 46, 26);
            _userBox = Field(_authPane, T("账号名", "Username"), null, 66, -149, 548, 64);
            _currentBox = SecretField(T("密码", "Password"), -211);
            _newBox = SecretField(T("新密码，至少 10 个字符", "New password, 10+ characters"), -211);
            _repeatBox = SecretField(T("再次输入密码", "Confirm password"), -273);
            _submit = ButtonAt(_authPane, "", 66, -346, 314, 52, SubmitLibraryAccount);
            Accent(_submit);
            _alternate = ButtonAt(_authPane, "", 392, -346, 222, 52, () =>
            {
                if (_accountPage == AccountPage.Change || _accountPage == AccountPage.Rename)
                {
                    ErasePasswords();
                    ShowCatalog();
                }
                else
                {
                    ShowAccountPage(_accountPage == AccountPage.Login ? AccountPage.Register : AccountPage.Login);
                }
            });
            _authHint = Label(_authPane, "", 66, -419, 548, 110, 19);
            _authHint.color = new Color32(73, 99, 124, 255);
            _songsPane = Rect("Catalog and permissions", block, 0, 0, 680, 530);
            _userLabel = LineLabel(_songsPane, 24, -64, 162, 41, 20);
            ButtonAt(_songsPane, T("改名", "Name"), 190, -66, 95, 38, () => ShowAccountPage(AccountPage.Rename));
            _userLabel.overflowMode = TextOverflowModes.Ellipsis;
            ButtonAt(_songsPane, T("刷新", "Refresh"), 295, -66, 103, 38, () => RunLibrary("refresh", RefreshLibraryAsync));
            ButtonAt(_songsPane, T("修改密码", "Password"), 408, -66, 136, 38, () => ShowAccountPage(AccountPage.Change));
            ButtonAt(_songsPane, T("退出", "Sign out"), 554, -66, 102, 38, () => RunLibrary("logout", async ct =>
            {
                await _library.LogoutAsync(ct);
                ShowAccountPage(AccountPage.Login);
                LibraryNotice(T("已退出谱库账号。", "Signed out."));
            }));
            _browsePane = Rect("Online songs", _songsPane, 0, 0, 680, 530);
            _keyword = Field(_browsePane, T("曲名、作者或文件名", "Title, artist or file"), null, 24, -116, 310, 100);
            _levelFilter = Field(_browsePane, T("等级 13+", "Level 13+"), null, 344, -116, 150, 6);
            var search = ButtonAt(_browsePane, T("搜索", "Search"), 504, -116, 152, 47, SearchLibrary);
            Accent(search);
            _keyword.onSubmit.AddListener(_ => SearchLibrary());
            _levelFilter.onSubmit.AddListener(_ => SearchLibrary());
            _catalogCount = LineLabel(_browsePane, 26, -173, 362, 41, 21);
            _previous = ButtonAt(_browsePane, "<", 403, -174, 59, 39, () => GoPage(-1));
            _pageLabel = LineLabel(_browsePane, 466, -173, 127, 41, 18);
            _pageLabel.alignment = TextAlignmentOptions.Center;
            _next = ButtonAt(_browsePane, ">", 597, -174, 59, 39, () => GoPage(1));
            for (var i = 0; i < LanLibraryClient.PageSize; i++)
            {
                var box = Rect("Library song", _browsePane, 24, -224 - 77 * i, 632, 71);
                box.gameObject.AddComponent<Image>().color = new Color32(233, 241, 249, 255);
                var image = Rect("Cover", box, 6, -6, 59, 59).gameObject.AddComponent<RawImage>();
                image.raycastTarget = false;
                image.enabled = false;
                var name = LineLabel(box, 76, -2, 401, 35, 22);
                var details = LineLabel(box, 76, -35, 405, 30, 17);
                name.overflowMode = details.overflowMode = TextOverflowModes.Ellipsis;
                details.color = new Color32(65, 90, 114, 255);
                var index = i;
                var download = ButtonAt(box, "", 491, -11, 132, 49, () => DownloadLibrarySong(index));
                _catalogRows.Add(new LibraryRow(box, name, details, image, download));
            }
            _empty = Label(_songsPane, "", 44, -232, 592, 222, 22);
            _empty.alignment = TextAlignmentOptions.Center;
            _catalog.gameObject.SetActive(false);
        }

        /// <summary>Masks input on desktop and requests the password keyboard on phones.</summary>
        private TMP_InputField SecretField(string hint, float y)
        {
            var field = Field(_authPane, hint, null, 66, y, 548, 256);
            field.contentType = TMP_InputField.ContentType.Password;
            field.asteriskChar = '*';
            return field;
        }

        /// <summary>Applies an accent to the single primary action or selected storage tab.</summary>
        private void Accent(Button button, bool selected = true)
        {
            button.targetGraphic.color = selected ? _catalogAccent : ButtonColor;
            TextOf(button).color = selected ? Color.white : Ink;
        }

        /// <summary>Shows one account screen and wipes all previous password fields.</summary>
        private void ShowAccountPage(AccountPage page)
        {
            ClearCovers();
            ErasePasswords();
            _notice.text = "";
            if (_accountPage == AccountPage.Rename) _userBox.text = "";
            _accountPage = page;
            bool rename = page == AccountPage.Rename;
            _userBox.characterLimit = rename ? 18 : 64;
            ((TMP_Text)_userBox.placeholder).text = rename ? T("联机名称", "Display name") : T("账号名", "Username");
            if (rename) _userBox.text = _library.PlayerName;
            if (page != AccountPage.Change && !rename)
            {
                _currentCatalog = null;
                _libraryPage = 0;
                _term = _level = _keyword.text = _levelFilter.text = "";
                foreach (var row in _catalogRows)
                {
                    row.Item = null;
                    row.Box.gameObject.SetActive(false);
                }
            }
            _songsPane.gameObject.SetActive(false);
            _authPane.gameObject.SetActive(true);
            var change = page == AccountPage.Change;
            var register = page == AccountPage.Register;
            _userBox.gameObject.SetActive(!change);
            _currentBox.gameObject.SetActive(!register && !rename);
            _currentBox.GetComponent<RectTransform>().anchoredPosition = new Vector2(66, change ? -149 : -211);
            ((TMP_Text)_currentBox.placeholder).text = change ? T("当前或临时密码", "Current or temporary password") : T("密码", "Password");
            _newBox.gameObject.SetActive(change || register);
            _repeatBox.gameObject.SetActive(change || register);
            _authTitle.text = rename ? T("修改名称  ·  账号 ", "Name  ·  Login ") + (string?)_library.Account?["username"] : change ? T("修改密码  ", "Change password  ") + (string?)_library.Account?["username"] :
                register ? T("注册谱库账号", "Register") : T("登录谱库账号", "Sign in");
            _authTitle.overflowMode = TextOverflowModes.Ellipsis;
            TextOf(_submit).text = rename ? T("保存名称", "Save name") : change ? T("修改并退出所有设备", "Change and sign out") :
                register ? T("提交注册", "Register") : T("登录", "Sign in");
            TextOf(_alternate).text = change || rename ? T("取消", "Cancel") :
                register ? T("已有账号，登录", "Back to sign in") : T("注册账号", "Register");
            _authHint.text = rename ? T("名称 1 至 18 个字符，下次进房生效。登录仍用原用户名。", "1–18 characters. Takes effect on next join. Your login stays the same.") : change
                ? T("密码修改后，ADX、Maj 和网页都需要重新登录。", "Sign in again on ADX, Maj and the website after changing your password.")
                : register ? T("账号名 2 至 32 个字符。新账号需管理员审批后才能下载。", "Use 2–32 characters. Downloads require administrator approval.")
                : T("忘记密码？请联系管理员核实身份。用临时密码登录后，点“修改密码”。\n游客可以直接返回联机页面进房。", "Forgot your password? Ask the administrator for a temporary password. Sign in, then choose Password. Rooms also accept guests.");
        }

        /// <summary>Clears editable fields regardless of which account tab is visible.</summary>
        private void ErasePasswords()
        {
            _currentBox.text = _newBox.text = _repeatBox.text = string.Empty;
        }

        /// <summary>Uses session memory only for an exact origin match.</summary>
        private void OpenLibrary(bool direct)
        {
            if (_session.Room != null || _session.Busy || _libraryWork != null)
            {
                return;
            }
            _fromList = direct;
            ShowDialog();
            try
            {
                var candidate = new LanLibraryClient(_address.text, AdxServer, MajServer);
                if (!Libraries.TryGetValue(candidate.Origin, out var client))
                {
                    client = candidate;
                    if (Libraries.Count >= 8)
                    {
                        Libraries.Clear();
                    }
                    Libraries[client.Origin] = client;
                }
                _library = client;
            }
            catch (ArgumentException)
            {
                _status.text = T("请先选择有效的 HTTPS 服务器。", "Select a valid HTTPS server first.");
                return;
            }
            _catalog.gameObject.SetActive(true);
            _catalog.SetAsLastSibling();
            _serverName.text = _library.Origin == AdxServer ? T("阿里云", "Aliyun") :
                _library.Origin == MajServer ? "Cloudflare" : _library.Origin;
            _keyword.text = _levelFilter.text = _term = _level = "";
            _userBox.text = "";
            _libraryPage = 0;
            _currentCatalog = null;
            if (_library.SignedIn)
            {
                ShowCatalog();
                RunLibrary("refresh", RefreshLibraryAsync);
            }
            else
            {
                ShowAccountPage(AccountPage.Login);
            }
            SetLibraryBusy(_libraryWork != null);
        }

        /// <summary>Provides one cancellable action at a time. Closing after installs rescans the local list once.</summary>
        private void CloseLibrary()
        {
            if (_libraryWork != null)
            {
                _libraryWork.Cancel();
                return;
            }
            ClearCovers();
            ErasePasswords();
            _userBox.text = "";
            _catalog.gameObject.SetActive(false);
            SyncNickname();
            if (_fromList || _refreshSongs)
            {
                _modal.gameObject.SetActive(false);
            }
            if (_refreshSongs && _songList != null && _session.Room == null)
            {
                _refreshSongs = false;
                _songList.RefreshChartLibrary();
            }
        }

        /// <summary>Sets the busy state for both pointer events and hardware-key submission.</summary>
        private void SetLibraryBusy(bool busy)
        {
            _inputs.interactable = !busy;
            TextOf(_exitCatalog).text = busy ? T("取消", "Cancel") :
                _refreshSongs ? T("返回选曲", "To songs") : T("返回", "Back");
        }

        /// <summary>Updates a plain-text inline status, never an untrusted response or a signed URL.</summary>
        private void LibraryNotice(string message, bool error = false)
        {
            _notice.color = error ? OfflineColor : _catalogAccent;
            _notice.text = message;
        }

        /// <summary>Starts an account, list or file request linked to the lifetime of the selection panel.</summary>
        private void RunLibrary(string action, Func<CancellationToken, Task> work)
        {
            if (_libraryWork != null || !_catalog.gameObject.activeInHierarchy)
            {
                return;
            }
            _libraryWork = CancellationTokenSource.CreateLinkedTokenSource(destroyCancellationToken);
            SetLibraryBusy(true);
            LibraryNotice(action == "download" ? T("正在连接下载源…", "Contacting download source…") :
                T("正在连接谱库…", "Contacting the library…"));
            RunLibraryAsync(action, work, _libraryWork).Forget();
        }

        /// <summary>Restores the controls on failure or cancellation, including after a revoked login.</summary>
        private async UniTask RunLibraryAsync(string action, Func<CancellationToken, Task> work, CancellationTokenSource source)
        {
            try
            {
                await work(source.Token);
            }
            catch (Exception error)
            {
                await UniTask.SwitchToMainThread();
                if (this == null)
                {
                    return;
                }
                var status = (error as LanRoomException)?.Status ?? 0;
                if (action == "logout" || (status == 401 && (action != "login" || _library.SignedIn)))
                {
                    _library.Clear();
                    ShowAccountPage(AccountPage.Login);
                }
                string reason;
                if (action == "logout")
                {
                    reason = T("已在本机退出，服务器未确认。", "Signed out locally. Server did not confirm.");
                }
                else if (source.IsCancellationRequested)
                {
                    reason = T("已取消。", "Canceled.");
                }
                else
                {
                    reason = status switch
                    {
                        400 => T("请检查账号、密码长度或等级格式。", "Check the account, password length or level."),
                        401 when action == "login" => T("账号或密码不正确，或账号已停用。", "Invalid sign-in or disabled account."),
                        401 => T("登录已失效，请重新登录。", "Your session expired. Sign in again."),
                        403 when action == "register" => T("当前已关闭注册。", "Registration is closed."),
                        403 when action == "change" => T("当前密码不正确。", "Incorrect current password."),
                        403 => T("没有权限，请刷新账号状态或联系管理员。", "Access denied. Refresh your permissions."),
                        404 when action == "download" => T("谱包已变动，请刷新目录。", "The file changed. Refresh the catalog."),
                        404 => T("该服务器暂不支持这项功能。", "This server does not support this feature."),
                        409 => T("账号名已存在。", "Username already exists."),
                        429 => T("请求过于频繁，请稍后再试。", "Too many requests. Try again later."),
                        503 => T("谱库暂时离线，请稍后再试。", "Library temporarily offline."),
                        _ when error is InvalidDataException => T("谱包或返回数据无效，未能导入。", "Invalid response or unsupported song package."),
                        _ when error is UnauthorizedAccessException || action == "download" && error is IOException =>
                            T("读写失败，请检查存储空间和文件权限。", "Check free space and file permissions."),
                        _ => T("连接失败，请检查服务器或网络后重试。", "Check the server and network, then retry.")
                    };
                }
                LibraryNotice(reason, true);
            }
            finally
            {
                await UniTask.SwitchToMainThread();
                if (ReferenceEquals(_libraryWork, source))
                {
                    _libraryWork = null;
                    if (this != null)
                    {
                        SetLibraryBusy(false);
                    }
                }
                source.Dispose();
            }
        }

        /// <summary>Handles sign-in, registration and a signed-in password change as separate operations.</summary>
        private void SubmitLibraryAccount()
        {
            var user = _userBox.text.Trim();
            if (_accountPage == AccountPage.Rename)
            {
                if (user.Length is 0 or > 18)
                {
                    LibraryNotice(T("请输入 1 至 18 个字符。", "Enter 1–18 characters."), true);
                    return;
                }
                RunLibrary("rename", async ct =>
                {
                    await _library.RenameAsync(user, ct);
                    _userBox.text = "";
                    ShowCatalog();
                    LibraryNotice(T("名称已更新，下次进房生效。", "Saved for your next room."));
                });
                return;
            }
            var current = _currentBox.text;
            var password = _newBox.text;
            var change = _accountPage == AccountPage.Change;
            var register = _accountPage == AccountPage.Register;
            if ((!change && user.Length < 2) || (!register && string.IsNullOrEmpty(current)))
            {
                LibraryNotice(T("请填写账号和当前密码。", "Enter your account and current password."), true);
                return;
            }
            if (change || register)
            {
                if (!LanLibraryClient.ValidPassword(password))
                {
                    LibraryNotice(T("密码至少 10 个字符，最多 256 字节。", "Use at least 10 characters and at most 256 bytes."), true);
                    return;
                }
                if (password != _repeatBox.text || (change && current == password))
                {
                    LibraryNotice(password != _repeatBox.text ? T("两次输入的新密码不一致。", "Passwords do not match.") :
                        T("新密码不能与当前密码相同。", "Choose a different password."), true);
                    return;
                }
            }
            ErasePasswords();
            if (change)
            {
                RunLibrary("change", async ct =>
                {
                    var previous = (string?)_library.Account?["username"] ?? "";
                    await _library.ChangePasswordAsync(current, password, ct);
                    ct.ThrowIfCancellationRequested();
                    ShowAccountPage(AccountPage.Login);
                    _userBox.text = previous;
                    LibraryNotice(T("密码已修改，所有设备已退出。请用新密码登录。", "Password changed. All devices signed out. Sign in again."));
                });
            }
            else if (register)
            {
                RunLibrary("register", async ct =>
                {
                    await _library.RegisterAsync(user, password, ct);
                    ct.ThrowIfCancellationRequested();
                    ShowAccountPage(AccountPage.Login);
                    _userBox.text = user;
                    LibraryNotice(T("注册成功。登录后可查看审批状态。", "Registered. Sign in to see your approval status."));
                });
            }
            else
            {
                RunLibrary("login", async ct =>
                {
                    await _library.LoginAsync(user, current, ct);
                    ct.ThrowIfCancellationRequested();
                    ShowCatalog();
                    if (_library.CanBrowse)
                    {
                        await FetchLibraryAsync(0, ct);
                    }
                });
            }
        }

        /// <summary>Shows the active identity even when an administrator has not approved downloads yet.</summary>
        private void ShowCatalog()
        {
            _notice.text = "";
            _authPane.gameObject.SetActive(false);
            _songsPane.gameObject.SetActive(true);
            _browsePane.gameObject.SetActive(_library.CanBrowse);
            _userLabel.text = _library.PlayerName;
            if (!_library.CanBrowse)
            {
                ClearCovers();
                _empty.text = (string?)_library.Account?["status"] == "pending"
                    ? T("账号等待审批\n获准后点上方“刷新”即可打开谱库。", "Waiting for approval.\nTap Refresh after an administrator approves your account.")
                    : T("当前账号还没有谱库权限。\n请联系管理员开通。", "Ask an administrator to enable library permissions.");
            }
            else
            {
                RenderLibrary();
            }
        }

        /// <summary>Refreshes permissions and the first page without loading the previous page's covers again.</summary>
        private async Task RefreshLibraryAsync(CancellationToken ct)
        {
            await _library.RefreshAsync(ct);
            ct.ThrowIfCancellationRequested();
            if (_library.CanBrowse)
            {
                await FetchLibraryAsync(0, ct);
                _browsePane.gameObject.SetActive(true);
                _userLabel.text = _library.PlayerName;
            }
            else
            {
                ShowCatalog();
            }
        }

        /// <summary>Searches by title, artist, filename or display level.</summary>
        private void SearchLibrary()
        {
            if (_libraryWork != null)
            {
                return;
            }
            _term = _keyword.text.Trim();
            _level = _levelFilter.text.Trim();
            RunLibrary("search", ct => FetchLibraryAsync(0, ct));
        }

        /// <summary>Requests one page from the selected chart source.</summary>
        private void GoPage(int direction)
        {
            var page = _libraryPage + direction;
            if (page >= 0)
            {
                RunLibrary("page", ct => FetchLibraryAsync(page, ct));
            }
        }

        /// <summary>Renders a single catalog; the transport source stays attached to each archive.</summary>
        private async Task FetchLibraryAsync(int page, CancellationToken ct)
        {
            var data = await _library.PageAsync(_term, _level, page, ct);
            ct.ThrowIfCancellationRequested();
            _currentCatalog = data;
            _libraryPage = page;
            RenderLibrary();
        }
        /// <summary>Checks availability before reading optional per-source counts.</summary>
        private static bool Online(JObject? source) => (bool?)source?["online"] == true;

        /// <summary>Returns the total number of matching songs for one source.</summary>
        private static int Total(JObject? source) => Online(source) ? Math.Max(0, (int?)source?["total"] ?? 0) : 0;

        /// <summary>Reuses the four row controls and loads only those thumbnails that can be seen.</summary>
        private void RenderLibrary()
        {
            ClearCovers();
            var data = _currentCatalog;
            _catalogCount.text = Online(data) ? T($"在线谱库  ·  共 {Total(data)} 首", $"Library  ·  {Total(data)} songs") :
                T("在线谱库", "Library");
            var items = data?["items"] as JArray;
            var pages = Math.Max(1, (int)Math.Ceiling(Total(data) / (double)LanLibraryClient.PageSize));
            _pageLabel.text = $"{_libraryPage + 1} / {pages}";
            _previous.interactable = _libraryPage > 0;
            _next.interactable = _libraryPage + 1 < pages;
            _empty.text = !Online(data) ? T("谱库暂时离线，请稍后刷新。", "Library offline. Refresh shortly.") :
                items == null || items.Count == 0 ? T("没有找到匹配的谱面。", "No matching songs.") : "";
            LibraryNotice(!_library.CanDownload ? T("此账号可浏览，下载需要管理员授权。", "Browse only. Ask an administrator for downloads.") :
                (bool?)data?["scanning"] == true ? T("目录正在更新，稍后可刷新。", "Catalog updating. Refresh shortly.") :
                _refreshSongs ? T("返回选曲后会自动刷新本地曲目。", "Return to songs to refresh the local collection.") : "");
            _coverWork = CancellationTokenSource.CreateLinkedTokenSource(destroyCancellationToken);
            for (var i = 0; i < _catalogRows.Count; i++)
            {
                var row = _catalogRows[i];
                var item = items != null && i < items.Count ? items[i] as JObject : null;
                row.Item = item;
                row.Box.gameObject.SetActive(item != null);
                if (item == null)
                {
                    continue;
                }
                var id = (string?)item["id"] ?? "";
                var size = (long?)item["bytes"] ?? 0;
                var levels = item["levels"] as JObject;
                var badges = levels == null ? "" : string.Join(" / ", levels.Properties().OrderBy(p => p.Name)
                    .Select(p => (string?)p.Value).Where(s => !string.IsNullOrWhiteSpace(s)));
                var title = (string?)item["title"] ?? (string?)item["filename"] ?? "?";
                var artist = (string?)item["artist"];
                row.Title.text = title + (string.IsNullOrWhiteSpace(artist) ? "" : " · " + artist);
                row.Details.text = (badges == "" ? "" : "Lv. " + badges + "   ") + $"{size / 1048576d:0.0} MB";
                var itemSource = (string?)item["source"] ?? "server";
                var local = LanChartPackage.HasLibraryChart(PlayerPrefs.GetString(LocalRecord(itemSource, id, size), ""));
                var eligible = LanRoomClient.IsHash(id) && size is >= 0 and <= LanChartPackage.MaxPackageBytes;
                TextOf(row.Download).text = local ? T("复查", "Recheck") : !eligible ? T("不可用", "Unavailable") :
                    _library.CanDownload ? T("下载", "Download") : T("未授权", "Locked");
                row.Download.interactable = _library.CanDownload && eligible;
                Accent(row.Download, row.Download.interactable);
                if ((bool?)item["hasCover"] == true && LanRoomClient.IsHash(id))
                {
                    LoadLibraryCoverAsync(row, itemSource, id, _coverWork.Token).Forget();
                }
            }
        }

        /// <summary>Indexes only a file fingerprint, never a password, profile or session token.</summary>
        private string LocalRecord(string source, string id, long size) =>
            "MajLibrary." + LanRoomClient.Hash(Encoding.UTF8.GetBytes($"{_library.Origin}/{source}/{id}/{size}"));

        /// <summary>Decodes small cover JPEGs on the main thread only if the row is still current.</summary>
        private async UniTask LoadLibraryCoverAsync(LibraryRow row, string source, string id, CancellationToken ct)
        {
            try
            {
                var bytes = await _library.CoverAsync(source, id, ct);
                await UniTask.SwitchToMainThread(ct);
                if (ct.IsCancellationRequested || bytes == null || this == null)
                {
                    return;
                }
                var texture = new Texture2D(2, 2, TextureFormat.RGB24, false);
                if (!ImageConversion.LoadImage(texture, bytes, true))
                {
                    Destroy(texture);
                    return;
                }
                var width = Mathf.Min(1f, (float)texture.height / texture.width);
                var height = Mathf.Min(1f, (float)texture.width / texture.height);
                row.Cover.uvRect = new Rect((1f - width) / 2, (1f - height) / 2, width, height);
                row.Cover.texture = texture;
                row.Cover.enabled = true;
            }
            catch (Exception error) when (error is not OutOfMemoryException)
            {
                // A missing or unreadable cover cannot block song selection.
            }
        }

        /// <summary>Cancels stale requests and destroys textures from the previous page.</summary>
        private void ClearCovers()
        {
            _coverWork?.Cancel();
            _coverWork?.Dispose();
            _coverWork = null;
            foreach (var row in _catalogRows)
            {
                if (row.Cover != null)
                {
                    if (row.Cover.texture != null)
                    {
                        Destroy(row.Cover.texture);
                        row.Cover.texture = null!;
                    }
                    row.Cover.enabled = false;
                }
            }
        }

        /// <summary>Downloads, checks and installs a single chart while keeping its source archive off disk.</summary>
        private void DownloadLibrarySong(int index)
        {
            var row = _catalogRows[index];
            if (row.Item is not JObject item || !_library.CanDownload || !row.Download.interactable)
            {
                return;
            }
            var source = (string?)item["source"] ?? "server";
            var id = (string?)item["id"] ?? "";
            var size = (long?)item["bytes"] ?? 0;
            RunLibrary("download", async ct =>
            {
                LibraryNotice(T("正在比对本地谱面和音乐…", "Checking local charts and audio…"));
                var identity = await _library.IdentityAsync(source, id, ct);
                if (identity is { } pair)
                {
                    var root = MajEnv.ChartDirectory;
                    var exists = await UniTask.RunOnThreadPool(() => LanChartPackage.ContainsPair(root, pair, ct),
                        cancellationToken: CancellationToken.None);
                    await UniTask.SwitchToMainThread();
                    ct.ThrowIfCancellationRequested();
                    if (this == null)
                    {
                        return;
                    }
                    if (exists)
                    {
                        TextOf(row.Download).text = T("本地已有", "On device");
                        row.Download.interactable = false;
                        Accent(row.Download, false);
                        LibraryNotice(T("音乐和谱面均与本地一致，已跳过下载。", "Identical chart and music found. Download skipped."));
                        return;
                    }
                }
                ct.ThrowIfCancellationRequested();
                var progress = new Progress<ChartDownload>(state =>
                {
                    if (this != null && !ct.IsCancellationRequested && _libraryWork?.Token == ct)
                    {
                        var total = state.Total > 0 ? state.Total : size;
                        var percent = total > 0 ? $"{Math.Min(100d, state.Received * 100d / total):0}%   " : "";
                        LibraryNotice(T("下载中  ", "Downloading  ") + percent +
                            $"{state.Received / 1048576d:0.0} MB   {state.BytesPerSecond / 1024d:0} KB/s");
                    }
                });
                var bytes = await _library.DownloadAsync(source, id, size, progress, ct);
                ct.ThrowIfCancellationRequested();
                LibraryNotice(T("正在校验并导入…", "Checking and installing…"));
                var saved = await UniTask.RunOnThreadPool(() => LanChartPackage.InstallLibrary(bytes, ct, identity),
                    cancellationToken: CancellationToken.None);
                await UniTask.SwitchToMainThread();
                if (this == null)
                {
                    return;
                }
                PlayerPrefs.SetString(LocalRecord(source, id, size), saved.Key);
                PlayerPrefs.Save();
                _refreshSongs = true;
                TextOf(row.Download).text = T("已下载", "Saved");
                row.Download.interactable = false;
                Accent(row.Download, false);
                LibraryNotice(saved.Added ? T("已导入 Online 曲集，返回选曲后自动刷新。", "Installed in Online. Return to songs to refresh.") :
                    T("本地已有相同音乐和谱面，已跳过重复导入。", "Already installed. Duplicate skipped."));
            });
        }
    }
}
