using MajdataPlay.Net.Lan;
using NUnit.Framework;
using Newtonsoft.Json.Linq;
using System;
using System.IO;
using System.Net;
using System.Threading;

#nullable enable
namespace MajdataPlay.Tests
{
    /// <summary>Exercises the library contract without accounts, external services or production files.</summary>
    public sealed class LanLibraryTests
    {
        [Test]
        public void ReplicaMissDoesNotDisableRoute()
        {
            Assert.AreEqual("missing", LanLibraryClient.RouteResult(LanLibraryClient.ObjectError(HttpStatusCode.NotFound)));
            Assert.AreEqual("missing", LanLibraryClient.RouteResult(new LanRoomException(404, "Missing")));
            var denied = LanLibraryClient.ObjectError(HttpStatusCode.Forbidden);
            Assert.IsFalse(denied is LanRoomException);
            Assert.AreEqual("network", LanLibraryClient.RouteResult(denied));
            Assert.AreEqual("network", LanLibraryClient.RouteResult(new IOException()));
            Assert.AreEqual("timeout", LanLibraryClient.RouteResult(new TimeoutException()));
            Assert.AreEqual("integrity", LanLibraryClient.RouteResult(new InvalidDataException()));
        }

        [Test]
        public void OrderedTicketsKeepGatewayFirstAndSkipDuplicates()
        {
            var plan = new JObject
            {
                ["version"] = 2, ["receipt"] = Guid.NewGuid().ToString("D"),
                ["routes"] = new JArray(new JObject { ["mode"] = "gateway" }, new JObject { ["mode"] = "oss" },
                    new JObject { ["mode"] = "gateway" }, new JObject { ["mode"] = "unknown" })
            };
            var actual = LanLibraryClient.OrderedRoutes(plan);
            Assert.That(actual.Length, Is.EqualTo(2));
            Assert.That((string?)actual[0]["mode"], Is.EqualTo("gateway"));
            Assert.That((string?)actual[1]["mode"], Is.EqualTo("oss"));
            plan["receipt"] = "bad";
            Assert.Throws<InvalidDataException>(() => LanLibraryClient.OrderedRoutes(plan));
        }

        [Test]
        public void OrderedTicketsNeverInsertDisabledRoutes()
        {
            var plan = new JObject
            {
                ["version"] = 2, ["receipt"] = Guid.NewGuid().ToString("D"), ["routes"] = new JArray()
            };
            Assert.That(LanLibraryClient.OrderedRoutes(plan), Is.Empty);
            plan["routes"] = new JArray(new JObject { ["mode"] = "cloudflare" }, new JObject { ["mode"] = "mirror" });
            Assert.That((string?)LanLibraryClient.OrderedRoutes(plan)[0]["mode"], Is.EqualTo("cloudflare"));
            plan["version"] = 3;
            Assert.Throws<InvalidDataException>(() => LanLibraryClient.OrderedRoutes(plan));
        }

        [Test]
        public void MirrorAndEdgeNeverAcceptArbitraryTicketDestinations()
        {
            var endpoint = "/api/library/archive";
            Assert.That(LanLibraryClient.IsArchiveUrl("mirror", new Uri(LanLibraryClient.Mirror + endpoint)), Is.True);
            Assert.That(LanLibraryClient.IsArchiveUrl("cloudflare", new Uri(LanLibraryClient.Edge + endpoint)), Is.True);
            foreach (var target in new[] { LanLibraryClient.Mirror + endpoint, LanLibraryClient.Edge + endpoint + "?test",
                LanLibraryClient.Edge + endpoint + "#x", LanLibraryClient.Edge + ".invalid" + endpoint,
                LanLibraryClient.Edge + ":444" + endpoint, LanLibraryClient.Edge + "/foo/../api/library/archive",
                LanLibraryClient.Edge.Replace("https:", "http:") + endpoint, "https://example.org" + endpoint })
            {
                Assert.That(LanLibraryClient.IsArchiveUrl("cloudflare", new Uri(target)), Is.False);
            }
        }

        [Test]
        public void LobbyHeartbeatsKeepHistoryButRejectScoreFrames()
        {
            var before = JObject.Parse(@"{ 'phase':'lobby', 'snapshot':10, 'round':0,
                'players':[{'id':'a'}], 'history':[{'round':1}], 'chat':['ready'] }");
            var after = LanCloudSocket.LiveRoom(before, new JArray(0, 11L, 999L));
            Assert.That((long?)after["serverNow"], Is.EqualTo(999));
            Assert.That((long?)before["snapshot"], Is.EqualTo(10));
            Assert.That(JToken.DeepEquals(before["history"], after["history"]), Is.True);
            var frame = new JArray(0, 12L, 1000L, "a", 99, 2, 4, 1, 2, 1, 1, 0, 0, 0, 0, 1, 250, true, false);
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(before, frame));
            before["startAt"] = 5000L;
            foreach (var phase in new[] { "drawing", "loading", "scheduled", "results" })
            {
                before["phase"] = phase;
                var updated = LanCloudSocket.LiveRoom(before, new JArray(0, 12L, 1000L));
                Assert.That((string?)updated["phase"], Is.EqualTo(phase));
                Assert.That((long?)updated["startAt"], Is.EqualTo(5000));
                Assert.That((long?)updated["serverNow"], Is.EqualTo(1000));
                Assert.That(JToken.DeepEquals(before["players"], updated["players"]), Is.True);
                Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(before, frame));
            }
            before["phase"] = "offline";
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(before, new JArray(0, 12L, 1000L)));
        }

        [Test]
        public void ScoreUpdatesStayOnTheirOwnSocketAndRound()
        {
            var before = JObject.Parse(@"{ 'round': 9, 'snapshot': 120, 'serverNow': 11, 'phase':'playing',
                'players': [ {'id':'a'}, {'id':'b'} ], 'history':[{'round':8}], 'chat':[{'name':'test'}] }");
            var frame = new JArray(9, 121L, 12L, "b", 97.54, 300, 500, 23, 32, 13, 55, 12, 9, 1, 4, 8, 1310, false, false);
            var after = LanCloudSocket.LiveRoom(before, frame);
            Assert.That(before["players"]![1]!["gameScore"], Is.Null);
            Assert.That(after["players"]![0]!["gameScore"], Is.Null);
            Assert.That((int?)after["players"]![1]!["gameScore"]!["combo"], Is.EqualTo(23));
            Assert.That((int?)after["players"]![1]!["gameScore"]!["progressMs"], Is.EqualTo(1310));
            Assert.That(JToken.DeepEquals(after["history"], before["history"]), Is.True);
            var ping = LanCloudSocket.LiveRoom(after, new JArray(9, 122, 14));
            Assert.That(JToken.DeepEquals(after["players"], ping["players"]), Is.True);
            Assert.That((long?)ping["snapshot"], Is.EqualTo(122));
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(after, frame));
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(null, frame));
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(before, new JArray(8, 122L, 14L)));
            frame[3] = "unknown";
            Assert.Throws<InvalidDataException>(() => LanCloudSocket.LiveRoom(before, frame));
        }
        /// <summary>Verifies literal plus signs and reserved query text are encoded for the PC gateway.</summary>
        [Test]
        public void FilterAndPaging()
        {
            var path = LanLibraryClient.CatalogPath(" a+b&c ", "13+", 2, "pc");
            Assert.That(path, Is.EqualTo("/api/library/charts?source=pc&limit=4&offset=8&q=a%2Bb%26c&level=13%2B"));
            Assert.Throws<ArgumentOutOfRangeException>(() => LanLibraryClient.CatalogPath("", "", -1, "pc"));
            Assert.Throws<ArgumentOutOfRangeException>(() => LanLibraryClient.CatalogPath("", "", 1, "other"));
        }

        /// <summary>Verifies that downloaded items cannot choose an account endpoint or another host.</summary>
        [Test]
        public void ChartAddress()
        {
            var id = new string('a', 64);
            Assert.That(LanLibraryClient.ItemPath("server", id, "download"), Is.EqualTo("/api/library/charts/" + id + "/download?source=server"));
            Assert.Throws<InvalidDataException>(() => LanLibraryClient.ItemPath("server", "../other", "download"));
            Assert.Throws<InvalidDataException>(() => LanLibraryClient.ItemPath("pc", id, "other"));
            Assert.Throws<InvalidDataException>(() => LanLibraryClient.ItemPath("all", id, "transfer"));
        }

        /// <summary>Only the configured provider can receive unauthenticated signed-object requests.</summary>
        [Test]
        public void StorageOrigin()
        {
            Assert.That(LanLibraryClient.IsStorageUrl(new Uri("https://sample.oss-cn-shanghai.aliyuncs.com/file?example=1")), Is.True);
            foreach (var address in new[] { "http://sample.oss-cn-shanghai.aliyuncs.com/file?x=1",
                "https://sample.oss-cn-shanghai.aliyuncs.com.example.org/file?x=1", "https://example.org/file", "https://example.org:81/" })
            {
                Assert.That(LanLibraryClient.IsStorageUrl(new Uri(address)), Is.False);
            }
        }

        /// <summary>No session or permission exists before authentication.</summary>
        [Test]
        public void AccountIsolation()
        {
            var client = new LanLibraryClient("rooms.example.org");
            Assert.That(client.Origin, Is.EqualTo("https://rooms.example.org"));
            Assert.That(client.SignedIn || client.CanDownload || client.CanBrowse, Is.False);
            Assert.Throws<ArgumentException>(() => new LanLibraryClient("http://rooms.example.org"));
            Assert.Throws<ArgumentException>(() => new LanLibraryClient("https://example.org/path"));
            Assert.Throws<ArgumentException>(() => new LanLibraryClient("https://name@example.org/"));
        }

        /// <summary>UTF-8 byte limits match the gateway.</summary>
        [Test]
        public void PasswordLength()
        {
            Assert.That(LanLibraryClient.ValidPassword("123456789"), Is.False);
            Assert.That(LanLibraryClient.ValidPassword(new string('a', 10)), Is.True);
            Assert.That(LanLibraryClient.ValidPassword(new string('中', 85)), Is.True);
            Assert.That(LanLibraryClient.ValidPassword(new string('中', 86)), Is.False);
        }

        /// <summary>A repacked chart matches only when the chart and music still match byte-for-byte.</summary>
        [Test]
        public void ImportedSongCanBeFoundWithoutTheArchive()
        {
            using var temporary = new TemporaryDirectory();
            var folder = temporary.Directory.CreateDirectory("Import").CreateDirectory("Renamed");
            var chart = folder.CreateFile("maidata.txt");
            var track = folder.CreateFile("track.mp3");
            var first = new byte[] { 97, 98, 99 };
            var other = new byte[] { 100, 101, 102 };
            chart.WriteAllBytes(first);
            track.WriteAllBytes(other);
            folder.CreateFile("bg.png").WriteAllBytes(other);
            using var sha = System.Security.Cryptography.SHA256.Create();
            string Hash(byte[] value) => BitConverter.ToString(sha.ComputeHash(value)).Replace("-", "").ToLowerInvariant();
            var pair = new LanChartPackage.LibraryPair(Hash(first), Hash(other), first.Length, other.Length);
            bool Match() => LanChartPackage.ContainsPair(temporary.Directory, pair, CancellationToken.None);
            Assert.That(Match(), Is.True);
            track.WriteAllBytes(first);
            Assert.That(Match(), Is.False);
            track.WriteAllBytes(other);
            chart.WriteAllBytes(other);
            Assert.That(Match(), Is.False);
            Assert.Throws<OperationCanceledException>(() =>
                LanChartPackage.ContainsPair(temporary.Directory, pair, new CancellationToken(true)));
        }

        /// <summary>Removing defaults is reversible and cannot mutate a named server or persist credentials.</summary>
        [Test]
        public void NamedServerRoundTrip()
        {
            var saved = LanServerPresets.Read("{bad");
            Assert.That(saved.Save(" My room ", "demo.example.org/", false), Is.True);
            Assert.That(saved.Items[0].Address, Is.EqualTo("https://demo.example.org"));
            Assert.That(saved.Save("MY ROOM", "new.example.org", false), Is.False);
            Assert.That(saved.Save("MY ROOM", "new.example.org:2443", true), Is.True);
            Assert.That(saved.Save("Aliyun", "new.example.org", true), Is.False);
            foreach (var address in new[] { "https://user:secret@example.org", "https://demo.example.org/?t=a",
                "https://demo.example.org/api", "http://demo.example.org", " " })
                Assert.That(saved.Save("Other", address, true), Is.False);
            saved.Remove(new LanServerPresets.Preset("Aliyun", "https://a.example.org", 1));
            var clone = LanServerPresets.Read(saved.Serialize());
            Assert.That(clone.HideAliyun, Is.True);
            Assert.That(clone.HideCloudflare, Is.False);
            Assert.That(clone.Items.Count, Is.EqualTo(1));
            Assert.That(clone.Items[0].Address, Is.EqualTo("https://new.example.org:2443"));
            clone.Remove(clone.Items[0]);
            Assert.That(LanServerPresets.Read(clone.Serialize()).Items.Count, Is.Zero);
        }

        /// <summary>Rejects empty, invalid and cancelled packages before creating a local collection.</summary>
        [Test]
        public void FileValidation()
        {
            Assert.Throws<InvalidDataException>(() => LanChartPackage.InstallLibrary(Array.Empty<byte>(), CancellationToken.None));
            Assert.Throws<InvalidDataException>(() => LanChartPackage.InstallLibrary(new byte[22], CancellationToken.None));
            Assert.Throws<OperationCanceledException>(() => LanChartPackage.InstallLibrary(new byte[25], new CancellationToken(true)));
            Assert.That(LanChartPackage.HasLibraryChart("../missing"), Is.False);
        }
    }
}
