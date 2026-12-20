using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using System;
using System.Collections.Generic;
using System.Linq;

#nullable enable
namespace MajdataPlay.Net.Lan
{
    /// <summary>Device-only bookmarks. Built-in endpoints come from the build, never from stored user input.</summary>
    internal sealed class LanServerPresets
    {
        internal const int Limit = 24;
        internal const int MaxAddress = 255;
        internal readonly List<Preset> Items = new();
        internal bool HideAliyun;
        internal bool HideCloudflare;

        /// <summary>A saved display name and validated server origin. Authentication belongs to the client.</summary>
        internal sealed record Preset(string Name, string Address, int Builtin = 0);

        /// <summary>Uses the same scheme, port and user-info policy as the room client.</summary>
        internal static string? Origin(string address)
        {
            if (string.IsNullOrWhiteSpace(address) || address.Length > MaxAddress ||
                address.Any(char.IsControl) || address.IndexOfAny(new[] { '\\', '@', '?', '#' }) >= 0)
                return null;
            try
            {
                var origin = new LanRoomClient(address).Authority;
                return origin.Length <= MaxAddress ? origin : null;
            }
            catch (Exception ex) when (ex is ArgumentException or UriFormatException)
            {
                return null;
            }
        }

        /// <summary>Resolve user aliases independently of the two localized built-in titles.</summary>
        internal int Find(string name) => Items.FindIndex(item => string.Equals(name.Trim(), item.Name, StringComparison.OrdinalIgnoreCase));

        /// <summary>Return false for invalid or conflicting changes without modifying any bookmark.</summary>
        internal bool Save(string name, string address, bool replace)
        {
            name = name.Trim();
            var origin = Origin(address);
            if (origin == null || name.Length is 0 or > 24 || name.Any(char.IsControl) ||
                name == "阿里云" || name.Equals("Aliyun", StringComparison.OrdinalIgnoreCase) ||
                name.Equals("Cloudflare", StringComparison.OrdinalIgnoreCase))
                return false;
            var index = Find(name);
            if (index >= 0 && !replace || index < 0 && Items.Count >= Limit)
                return false;
            if (index >= 0)
                Items.RemoveAt(index);
            Items.Insert(0, new Preset(name, origin));
            return true;
        }

        /// <summary>Deleting a default hides it. Restoring defaults never modifies custom entries.</summary>
        internal void Remove(Preset preset)
        {
            if (preset.Builtin == 1)
                HideAliyun = true;
            else if (preset.Builtin == 2)
                HideCloudflare = true;
            else
                Items.Remove(preset);
        }

        /// <summary>Persist only aliases, validated origins and visibility flags.</summary>
        internal string Serialize()
        {
            var saved = new JArray();
            foreach (var item in Items)
                saved.Add(new JObject { ["name"] = item.Name, ["address"] = item.Address });
            return new JObject { ["items"] = saved, ["hideA"] = HideAliyun, ["hideB"] = HideCloudflare }.ToString(Formatting.None);
        }

        /// <summary>Recover from malformed or outdated local preferences without breaking song selection.</summary>
        internal static LanServerPresets Read(string value)
        {
            var result = new LanServerPresets();
            if (value.Length is 0 or > 65536)
                return result;
            try
            {
                var data = JObject.Parse(value);
                result.HideAliyun = data["hideA"]?.Type == JTokenType.Boolean && (bool)data["hideA"]!;
                result.HideCloudflare = data["hideB"]?.Type == JTokenType.Boolean && (bool)data["hideB"]!;
                if (data["items"] is JArray items)
                {
                    foreach (var item in items.Take(Limit).Reverse())
                    {
                        if (item is JObject row && row["name"]?.Type == JTokenType.String && row["address"]?.Type == JTokenType.String)
                            result.Save((string)row["name"]!, (string)row["address"]!, false);
                    }
                }
            }
            catch (JsonException)
            {
                return new LanServerPresets();
            }
            return result;
        }
    }
}
