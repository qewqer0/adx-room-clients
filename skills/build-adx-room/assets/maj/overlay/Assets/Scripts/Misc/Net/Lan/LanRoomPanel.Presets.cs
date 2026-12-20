using System;
using System.Collections.Generic;
using TMPro;
using UnityEngine;
using UnityEngine.UI;
using Preset = MajdataPlay.Net.Lan.LanServerPresets.Preset;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Local room server bookmarks shared with the catalog through the selected origin.</summary>
    internal sealed partial class LanRoomPanel
    {
        private const string ServerPresetKey = "LanRoomServersV1";

        /// <summary>Build the bookmark sheet once. Repaint rows on changes, never on every frame.</summary>
        private void BuildPresets(RectTransform card, Button aliyun, Button cloudflare)
        {
            const int rows = 4;
            var saved = LanServerPresets.Read(PlayerPrefs.GetString(ServerPresetKey));
            var visible = new List<Preset>();
            var sheet = Rect("Server presets", card, 0, 0, 680, 590);
            sheet.gameObject.AddComponent<Image>().color = new Color32(247, 251, 254, 255);
            Label(sheet, T("服务器预设", "Server presets"), 26, -10, 305, 51, 29);
            var restore = ButtonAt(sheet, T("恢复内置", "Restore"), 385, -16, 144, 42, () => { });
            ButtonAt(sheet, T("返回", "Back"), 542, -16, 112, 42, () => sheet.gameObject.SetActive(false));
            var name = Field(sheet, T("预设名称", "Preset name"), null, 26, -73, 397, 24);
            var server = Field(sheet, T("服务器 HTTPS 地址", "Server HTTPS address"), null, 26, -128, 628, LanServerPresets.MaxAddress);
            var save = ButtonAt(sheet, T("保存并使用", "Save & use"), 435, -73, 219, 47, () => { });
            save.targetGraphic.color = new Color32(149, 218, 240, 255);
            var hint = LineLabel(sheet, 26, -179, 628, 40, 18);
            hint.richText = false;
            hint.overflowMode = TextOverflowModes.Ellipsis;
            var pageText = LineLabel(sheet, 288, -529, 106, 43, 20);
            pageText.alignment = TextAlignmentOptions.Center;
            var page = 0;
            var previous = ButtonAt(sheet, T("上一页", "Prev"), 26, -527, 147, 44, () => { });
            var next = ButtonAt(sheet, T("下一页", "Next"), 507, -527, 147, 44, () => { });
            var groups = new RectTransform[rows];
            var names = new TMP_Text[rows];
            var origins = new TMP_Text[rows];
            var removes = new Button[rows];
            var editButtons = new Button[rows];
            Preset? pending = null;
            var overwrite = false;
            for (var i = 0; i < rows; i++)
            {
                var index = i;
                var group = groups[i] = Rect("Saved server", sheet, 26, -224 - i * 74, 628, 69);
                group.gameObject.AddComponent<Image>().color = new Color32(234, 243, 249, 255);
                names[i] = LineLabel(group, 10, -2, 325, 33, 21);
                origins[i] = LineLabel(group, 10, -34, 325, 28, 16);
                names[i].richText = origins[i].richText = false;
                names[i].overflowMode = origins[i].overflowMode = TextOverflowModes.Ellipsis;
                ButtonAt(group, T("使用", "Use"), 344, -11, 86, 47, () => Apply(Current(index)));
                editButtons[i] = ButtonAt(group, T("编辑", "Edit"), 438, -11, 86, 47, () => Edit(Current(index)));
                removes[i] = ButtonAt(group, T("删除", "Del"), 532, -11, 86, 47, () => Delete(Current(index)));
            }
            restore.onClick.AddListener(Restore);
            save.onClick.AddListener(Save);
            previous.onClick.AddListener(() => { page--; Paint(); });
            next.onClick.AddListener(() => { page++; Paint(); });
            name.onValueChanged.AddListener(_ => Cancel());
            server.onValueChanged.AddListener(_ => Cancel());
            ButtonAt(_connect, T("服务器预设", "Presets"), 474, -134, 180, 47, Open);
            Paint();
            sheet.gameObject.SetActive(false);

            Preset Current(int index) => visible[page * rows + index];

            void Open()
            {
                if (_session.Busy || _session.Room != null) return;
                page = 0;
                name.text = string.Empty;
                server.text = _address.text;
                Paint();
                hint.text = T("填名称和地址即可保存。仅在本机生效。", "Enter a name and address to save on this device.");
                sheet.SetAsLastSibling();
                sheet.gameObject.SetActive(true);
            }

            void Cancel()
            {
                overwrite = false;
                pending = null;
                TextOf(save).text = T("保存并使用", "Save & use");
                foreach (var button in removes)
                    TextOf(button).text = T("删除", "Del");
                hint.text = string.Empty;
            }

            void Paint()
            {
                Cancel();
                visible.Clear();
                aliyun.gameObject.SetActive(!saved.HideAliyun);
                cloudflare.gameObject.SetActive(!saved.HideCloudflare);
                restore.interactable = saved.HideAliyun || saved.HideCloudflare;
                if (!saved.HideAliyun) visible.Add(new Preset(T("阿里云", "Aliyun"), AdxServer, 1));
                if (!saved.HideCloudflare) visible.Add(new Preset("Cloudflare", MajServer, 2));
                visible.AddRange(saved.Items);
                var count = Math.Max(1, (visible.Count + rows - 1) / rows);
                page = Mathf.Clamp(page, 0, count - 1);
                previous.interactable = page > 0;
                next.interactable = page < count - 1;
                pageText.text = $"{page + 1} / {count}";
                for (var i = 0; i < rows; i++)
                {
                    var show = page * rows + i < visible.Count;
                    groups[i].gameObject.SetActive(show);
                    if (!show) continue;
                    var item = Current(i);
                    names[i].text = item.Name + (item.Builtin == 0 ? string.Empty : T("（内置）", " (default)"));
                    origins[i].text = item.Address;
                    editButtons[i].interactable = item.Builtin == 0;
                }
            }

            void Persist()
            {
                PlayerPrefs.SetString(ServerPresetKey, saved.Serialize());
                PlayerPrefs.Save();
                Paint();
            }

            void Restore()
            {
                saved.HideAliyun = saved.HideCloudflare = false;
                page = 0;
                Persist();
                hint.text = T("已恢复内置服务器，保留自建服。", "Default presets restored. Custom presets kept.");
            }

            void Apply(Preset item)
            {
                SelectServer(item.Address);
                sheet.gameObject.SetActive(false);
            }

            void Edit(Preset item)
            {
                Cancel();
                name.text = item.Name;
                server.text = item.Address;
                hint.text = T("同名可更新地址，改名会另存一份。", "Keep the name to update, or rename to save a copy.");
            }

            void Delete(Preset item)
            {
                if (pending != item)
                {
                    Cancel();
                    pending = item;
                    var row = visible.IndexOf(item) % rows;
                    TextOf(removes[row]).text = T("确认", "OK");
                    hint.text = T("再点确认移除，当前地址不变。", "Confirm removal. Current address will be kept.");
                    return;
                }
                saved.Remove(item);
                Persist();
                hint.text = T("已从本机预设中移除。", "Removed from this device.");
            }

            void Save()
            {
                var alias = name.text.Trim();
                var origin = LanServerPresets.Origin(server.text);
                var replace = overwrite;
                Cancel();
                if (origin == null)
                {
                    hint.text = T("请填写 HTTPS 地址，不含路径、账号或参数。", "Use HTTPS without paths, account details or queries.");
                    return;
                }
                var index = saved.Find(alias);
                if (index >= 0 && !replace && saved.Items[index].Address != origin)
                {
                    overwrite = true;
                    TextOf(save).text = T("确认覆盖", "Replace");
                    hint.text = T("已存在同名预设，确认后将更新地址。", "A preset has this name. Confirm to update it.");
                    return;
                }
                if (!saved.Save(alias, origin, true))
                {
                    hint.text = index < 0 && saved.Items.Count >= LanServerPresets.Limit
                        ? T("已保存 24 个自建服，请先删除一个。", "24 custom presets saved. Remove one first.")
                        : T("请填写名称，不能使用内置服务器名称。", "Enter a name different from a default.");
                    return;
                }
                page = 0;
                Persist();
                Apply(saved.Items[0]);
            }
        }
    }
}
