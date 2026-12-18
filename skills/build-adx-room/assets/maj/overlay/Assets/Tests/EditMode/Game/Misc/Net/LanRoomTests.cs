using Cysharp.Threading.Tasks;
using MajdataPlay.Net.Lan;
using MajdataPlay.Tests.Game.Misc.Support;
using Newtonsoft.Json.Linq;
using NUnit.Framework;
using System.Collections;
using System.IO;
using System.IO.Compression;
using ZipCompressionLevel = System.IO.Compression.CompressionLevel;
using System.Text;
using System.Linq;
using System.Net;
using System.Threading;
using UnityEngine;
using UnityEngine.TestTools;

#nullable enable
namespace MajdataPlay.Tests
{
    /// <summary>Covers identity checks and the clock correction used for LAN games.</summary>
    public sealed class LanRoomTests
    {
        /// <summary>Uses byte counts and handles missing lengths without a false completion.</summary>
        [Test]
        public void PackageProgressHandlesUnknownAndChangingLengths()
        {
            Assert.That(new ChartDownload(80, 0, 0).Fraction, Is.Null);
            Assert.That(new ChartDownload(80, 320, 0).Fraction, Is.EqualTo(0.25f));
            Assert.That(new ChartDownload(320, 300, 0).Fraction, Is.LessThan(1f));
            Assert.That(new ChartDownload(320, 320, 0, true).Fraction, Is.EqualTo(1f));
        }

        /// <summary>Both supported cover formats produce a bounded picture without changing the package identity.</summary>
        [TestCase("bg.png")]
        [TestCase("bg.jpg")]
        public void NominationUsesSmallJpeg(string name)
        {
            var texture = new Texture2D(384, 192, TextureFormat.RGB24, false);
            try
            {
                var pixels = new Color32[384 * 192];
                for (var i = 0; i < pixels.Length; i++)
                {
                    pixels[i] = new Color32((byte)(i % 251), (byte)(i % 53), 145, 255);
                }
                texture.SetPixels32(pixels);
                texture.Apply();
                var image = name.EndsWith(".jpg") ? texture.EncodeToJPG() : texture.EncodeToPNG();
                using var stream = new MemoryStream();
                using (var zip = new ZipArchive(stream, ZipArchiveMode.Create, true))
                {
                    using var entry = zip.CreateEntry(name).Open();
                    entry.Write(image, 0, image.Length);
                }
                var package = stream.ToArray();
                var original = LanRoomClient.Hash(package);
                var encoded = LanChartPackage.CreateThumbnail(package);
                Assert.That(encoded, Is.Not.Null.And.Not.Empty);
                Assert.That(encoded!.Length, Is.LessThanOrEqualTo(4800));
                var decoded = LanChartPackage.ReadThumbnail(encoded);
                Assert.That(decoded, Is.Not.Null);
                Assert.That(texture.LoadImage(decoded!), Is.True);
                Assert.That(texture.width, Is.EqualTo(72));
                Assert.That(texture.height, Is.EqualTo(36));
                Assert.That(LanRoomClient.Hash(package), Is.EqualTo(original));
            }
            finally
            {
                Object.DestroyImmediate(texture);
            }
        }

        [Test]
        public void MissingOrMalformedThumbnailIsOptional()
        {
            Assert.That(LanChartPackage.CreateThumbnail(BuildPackage(false, ZipCompressionLevel.Fastest)), Is.Null);
            Assert.That(LanChartPackage.ReadThumbnail(null), Is.Null);
            Assert.That(LanChartPackage.ReadThumbnail("invalid!"), Is.Null);
            Assert.That(LanChartPackage.ReadThumbnail(new string('A', 4804)), Is.Null);
            Assert.That(LanChartPackage.ReadThumbnail("/9j/2Q=="), Is.Null);
        }

        /// <summary>Checks an immediate ADX settlement and the separate archived result.</summary>
        [Test]
        public void AdxLobbyCanReturnAfterSettlement()
        {
            var owner = new GameObject("ADX settlement");
            try
            {
                var session = owner.AddComponent<LanRoomSession>();
                var client = new LanRoomClient("https://rooms.example.org");
                PrivateMember.SetProperty(client, nameof(LanRoomClient.IsCloud), true);
                PrivateMember.SetField(session, "_client", client);
                var room = JObject.Parse(@"{'phase':'lobby','snapshot':4,'round':2,'roomControls':true,
                    'individualReturn':true,'lastResult':{'round':2},'roomType':'rotation'}");
                PrivateMember.Invoke(session, "Accept", room, 1d, 2d);
                Assert.That(session.CanReturn, Is.True);
                Assert.That((int?)session.LastResult?["round"], Is.EqualTo(2));
                var returned = false;
                session.ReturnToPreparation(() => returned = true);
                Assert.That(returned, Is.True);
                room["roomControls"] = false;
                Assert.That(session.CanReturn, Is.False);
            }
            finally
            {
                Object.DestroyImmediate(owner);
            }
        }

        /// <summary>Only the selected guest may publish the exact frozen nomination.</summary>
        [Test]
        public void DrawChecksWinnerSlotAndContent()
        {
            var owner = new GameObject("ADX draw");
            try
            {
                var session = owner.AddComponent<LanRoomSession>();
                var room = JObject.Parse(@"{'phase':'drawing','snapshot':3,'roomType':'random','round':1,
                    'host':'h','you':'g','draw':{'winnerId':'g','candidates':[
                    {'playerId':'g','chartHash':'hash','difficulty':'5'}]}}");
                PrivateMember.Invoke(session, "Accept", room, 1d, 2d);
                Assert.That(session.MustDeliver, Is.False);
                PrivateMember.SetField(session, "_nomination", (new byte[1], "hash", "zip", "5"));
                Assert.That(session.MustDeliver, Is.True);
                room["draw"]!["winnerId"] = "other";
                Assert.That(session.MustDeliver, Is.False);
                room["draw"]!["winnerId"] = "g";
                PrivateMember.SetField(session, "_nomination", (new byte[1], "hash", "zip", "4"));
                Assert.That(session.MustDeliver, Is.False);
                PrivateMember.SetField(session, "_nomination", (new byte[1], "other", "zip", "5"));
                Assert.That(session.MustDeliver, Is.False);
                room["phase"] = "lobby";
                Assert.That(session.CanToggleReady, Is.False);
                room["phase"] = "loading";
                room["chartId"] = "new:5";
                room["players"] = JArray.Parse("[{'id':'g','inRound':false}]");
                PrivateMember.SetField(session, "_autoPrepareId", "new:5");
                Assert.That(session.CanRetryDraw, Is.False);
                room["players"]![0]!["inRound"] = true;
                Assert.That(session.CanRetryDraw, Is.True);
                session.RetryDraw();
                Assert.That(session.CanRetryDraw, Is.False);
                Assert.That(PrivateMember.GetField<string?>(session, "_autoPrepareId"), Is.Null);
            }
            finally
            {
                Object.DestroyImmediate(owner);
            }
        }

        /// <summary>Accepts a newly created room before the host shares a chart.</summary>
        /// <param name="explicitNull">Whether the server sends an explicit JSON null for the song.</param>
        [TestCase(false)]
        [TestCase(true)]
        public void EmptyRoomSnapshotDoesNotRequireASong(bool explicitNull)
        {
            var owner = new GameObject("Empty LAN room test");
            try
            {
                var session = owner.AddComponent<LanRoomSession>();
                var snapshot = new JObject
                {
                    ["snapshot"] = 1,
                    ["code"] = "0033",
                    ["chartId"] = string.Empty,
                    ["phase"] = "lobby"
                };
                if (explicitNull)
                {
                    snapshot["song"] = JValue.CreateNull();
                }

                Assert.DoesNotThrow(() => PrivateMember.Invoke(session, "Accept", snapshot, 1d, 2d));
                Assert.That(session.Code, Is.EqualTo("0033"));
                Assert.That(session.RoomSong, Is.Null);
                Assert.That(session.Revision, Is.EqualTo(1));
            }
            finally
            {
                Object.DestroyImmediate(owner);
            }
        }

        /// <summary>Room preparation accepts a chart with the same recoverable hold syntax as solo play.</summary>
        /// <returns>The test coroutine.</returns>
        [UnityTest]
        public IEnumerator RoomPreparationAcceptsCompatibleChartSyntax()
        {
            return UniTask.ToCoroutine(async () =>
            {
                using var temporary = new TemporaryDirectory();
                using var environment = new MajEnvScope();
                var root = environment.UseTemporaryLayout(temporary);
                var source = ChartFixture.CreateChart(root, "Source", "Legacy hold", withMaidata: false);
                source.CreateFile("maidata.txt").WriteAllText("&title=Legacy hold\n&lv_5=13+\n&inote_5=(120){4}1/71h[4:1],2,3,4,E\n");
                using var song = SongDetail.Load(source, null, default);
                var bytes = LanChartPackage.Create(song, default);
                var hash = LanRoomClient.Hash(bytes);
                using var imported = LanChartPackage.Import(bytes, hash, default);

                var owner = new GameObject("Room chart preparation test");
                try
                {
                    var session = owner.AddComponent<LanRoomSession>();
                    var chartId = hash + ":5";
                    PrivateMember.SetProperty(session, nameof(LanRoomSession.Room), new JObject
                    {
                        ["chartId"] = chartId,
                        ["song"] = new JObject { ["id"] = hash, ["difficulty"] = "5" }
                    });

                    await PrivateMember.Invoke<UniTask>(session, "PrepareChartAsync", false, CancellationToken.None);

                    Assert.That(PrivateMember.GetField<string>(session, "_preparedId"), Is.EqualTo(chartId));
                }
                finally
                {
                    Object.DestroyImmediate(owner);
                }
            });
        }

        /// <summary>Queues and cancels readiness before the publishing host has a selected chart on the server.</summary>
        [Test]
        public void HostCanQueueReadyDuringPublication()
        {
            var owner = new GameObject("Queued readiness test");
            try
            {
                var session = owner.AddComponent<LanRoomSession>();
                PrivateMember.SetProperty(session, nameof(LanRoomSession.Room), new JObject
                {
                    ["phase"] = "lobby", ["host"] = "test", ["you"] = "test"
                });
                PrivateMember.SetProperty(session, nameof(LanRoomSession.Busy), true);
                PrivateMember.SetProperty(session, nameof(LanRoomSession.IsPublishing), true);
                Assert.That(session.CanToggleReady, Is.True);

                session.ToggleReady();
                Assert.That(session.ReadyQueued, Is.True);
                Assert.That(session.Ready, Is.False);
                session.ToggleReady();
                Assert.That(session.ReadyQueued, Is.False);
                session.ToggleReady();

                Assert.That(PrivateMember.Invoke<bool>(session, "FinishPublication"), Is.True);
                Assert.That(session.ReadyQueued, Is.False);
                Assert.That(session.CanToggleReady, Is.False);
            }
            finally
            {
                Object.DestroyImmediate(owner);
            }
        }

        /// <summary>Offline leave clears the room and cancels its outstanding work even when the UI was busy.</summary>
        [Test]
        public void LeaveRoomClearsLocalMembershipWithoutTransport()
        {
            var owner = new GameObject("Offline LAN test");
            try
            {
                var session = owner.AddComponent<LanRoomSession>();
                PrivateMember.SetProperty(session, nameof(LanRoomSession.Room), new JObject { ["code"] = "1234" });
                PrivateMember.SetProperty(session, nameof(LanRoomSession.Busy), true);
                PrivateMember.SetProperty(session, nameof(LanRoomSession.IsPublishing), true);
                PrivateMember.SetProperty(session, nameof(LanRoomSession.ReadyQueued), true);
                PrivateMember.SetField(session, "_member", "previous-room");
                PrivateMember.SetField(session, "_polling", true);
                var previousWork = PrivateMember.GetField<CancellationTokenSource>(session, "_membershipWork").Token;

                session.LeaveRoom();

                Assert.That(session.Room, Is.Null);
                Assert.That(session.Busy, Is.False);
                Assert.That(session.IsPublishing, Is.False);
                Assert.That(session.ReadyQueued, Is.False);
                Assert.That(PrivateMember.GetField<bool>(session, "_polling"), Is.False);
                Assert.That(previousWork.IsCancellationRequested, Is.True);
                Assert.That(PrivateMember.GetField<CancellationTokenSource>(session, "_membershipWork").IsCancellationRequested,
                    Is.False);
            }
            finally
            {
                Object.DestroyImmediate(owner);
            }
        }

        /// <summary>High-latency samples cannot shift a fresh synchronized start.</summary>
        [Test]
        public void ClockUsesTheBestRecentRequestMidpoint()
        {
            var clock = new LanRoomClock();
            clock.Observe(5000, 1000, 1020);
            clock.Observe(5300, 1100, 1400);
            Assert.That(clock.ToLocal(9000), Is.EqualTo(5010));
            clock.Observe(23000, 14000, 14300);
            Assert.That(clock.ToLocal(23000), Is.EqualTo(14150));
        }

        /// <summary>The same certificate pin cannot be reused for an IP outside its SAN.</summary>
        [Test]
        public void CertificateCheckRequiresExactBinaryIp()
        {
            var san = new byte[] { 0x30, 6, 0x87, 4, 127, 0, 0, 1 };
            Assert.That(LanRoomClient.ContainsIp(san, new byte[] { 127, 0, 0, 1 }), Is.True);
            Assert.That(LanRoomClient.ContainsIp(san, new byte[] { 127, 0, 0, 2 }), Is.False);
            Assert.That(LanRoomClient.ContainsIp(san[0..^1], new byte[] { 127, 0, 0, 1 }), Is.False);
        }

        /// <summary>First-use trust is limited to local IPv4 addresses and never applies to a public IP.</summary>
        /// <param name="address">The configured LAN host IP.</param>
        /// <param name="allowed">Whether the host can bootstrap a fingerprint.</param>
        [TestCase("192.168.1.4", true)]
        [TestCase("127.0.0.1", true)]
        [TestCase("172.31.50.7", true)]
        [TestCase("172.32.50.7", false)]
        [TestCase("203.0.113.42", false)]
        [TestCase("::ffff:192.168.1.4", false)]
        public void BootstrapTrustScopeRequiresLocalIp(string address, bool allowed)
        {
            Assert.That(LanRoomClient.IsLocalTrustAddress(IPAddress.Parse(address)), Is.EqualTo(allowed));
        }

        /// <summary>The room address accepts a plain LAN endpoint but scope includes the entire HTTPS authority.</summary>
        [Test]
        public void TrustKeyCanonicalizesAddressWithPort()
        {
            var client = new LanRoomClient(" 192.168.1.4:8767 ");
            Assert.That(client.Authority, Is.EqualTo("https://192.168.1.4:8767"));
            Assert.Throws<System.ArgumentException>(() => new LanRoomClient("http://192.168.1.4:8767"));
            client.RestoreTrust(new string('A', 64));
            Assert.That(client.Fingerprint, Is.EqualTo(new string('a', 64)));
        }

        /// <summary>Cloud DNS uses normal TLS rather than the private LAN trust cache.</summary>
        [Test]
        public void CloudEndpointUsesSystemCertificateValidation()
        {
            var client = new LanRoomClient("https://rooms.example.test");
            client.RestoreTrust(new string('a', 64));
            Assert.That(client.Fingerprint, Is.Empty);
            Assert.That(new LanRoomClient("http://127.0.0.1:8788").Authority, Is.EqualTo("http://127.0.0.1:8788"));
            Assert.Throws<System.ArgumentException>(() => new LanRoomClient("http://rooms.example.test"));
        }

        /// <summary>Equivalent resources deduplicate across archive order and compression.</summary>
        [Test]
        public void CloudChartHashIsIndependentOfZipMetadata()
        {
            var first = BuildPackage(false, ZipCompressionLevel.Fastest);
            var second = BuildPackage(true, ZipCompressionLevel.NoCompression);
            Assert.That(LanRoomClient.Hash(first), Is.Not.EqualTo(LanRoomClient.Hash(second)));
            Assert.That(LanChartPackage.ContentHash(first, default), Is.EqualTo(LanChartPackage.ContentHash(second, default)));
        }

        /// <summary>Cloud charts stay available beyond the LAN cache limit and outside the temporary cache.</summary>
        [Test]
        public void CloudChartsRemainAvailableByContentHash()
        {
            using var temporary = new TemporaryDirectory();
            using var environment = new MajEnvScope();
            var root = environment.UseTemporaryLayout(temporary);
            var first = string.Empty;
            for (var i = 0; i < 5; i++)
            {
                var source = ChartFixture.CreateChart(root, $"Source-{i}", $"Cloud chart {i}", coverName: "bg.png");
                using var song = SongDetail.Load(source, null, default);
                var (bytes, contentHash) = LanChartPackage.Create(song, true, default);
                Assert.That(contentHash, Is.EqualTo(LanChartPackage.ContentHash(bytes, default)));
                using var imported = LanChartPackage.Import(bytes, LanRoomClient.Hash(bytes), default, contentHash);
                if (i == 0)
                {
                    first = contentHash!;
                }
            }

            using var cached = LanChartPackage.OpenCached(first, default, cloud: true);
            Assert.That(cached, Is.Not.Null);
            Assert.That(LanChartPackage.ReadCachedCover(first, default, cloud: true), Is.EqualTo(new byte[] { 4, 5, 6 }));
            Assert.That(MajEnv.CacheDirectory.FindDirectory("LanRooms"), Is.Null);
        }

        /// <summary>Builds an in-memory package to exercise canonical content hashing.</summary>
        /// <param name="reverse">Whether to reverse the resource insertion order.</param>
        /// <param name="compression">The ZIP compression used by the fixture.</param>
        /// <returns>The package bytes.</returns>
        private static byte[] BuildPackage(bool reverse, ZipCompressionLevel compression)
        {
            var paths = new[] { "maidata.txt", "track.wav" };
            using var bytes = new MemoryStream();
            using (var zip = new ZipArchive(bytes, ZipArchiveMode.Create, true))
            {
                foreach (var path in reverse ? paths.Reverse() : paths)
                {
                    using var entry = zip.CreateEntry(path, compression).Open();
                    var raw = Encoding.UTF8.GetBytes(path);
                    entry.Write(raw, 0, raw.Length);
                }
            }
            return bytes.ToArray();
        }

        /// <summary>A package with a mismatched digest is rejected before any local storage is touched.</summary>
        [Test]
        public void WrongPackageHashIsRejectedBeforeExtraction()
        {
            Assert.Throws<InvalidDataException>(() => LanChartPackage.Import(new byte[] { 1, 2, 3 }, new string('0', 64), default));
        }

        /// <summary>Wire field names and integer counts survive Android managed stripping.</summary>
        [Test]
        public void NativeScoreHasTheChartroomFieldNames()
        {
            var score = new LanScore(99.7354, 1642, 1800, 100, 413, 510, 50, 12, 1, 2, 16, 20).ToJson();
            Assert.That((double?)score["achievement"], Is.EqualTo(99.7354));
            Assert.That((int?)score["dxScore"], Is.EqualTo(1642));
            Assert.That((int?)score["maxCombo"], Is.EqualTo(413));
            Assert.That((int?)score["miss"], Is.EqualTo(2));
        }

        /// <summary>Verifies a member without a score does not break the ranking or readiness display.</summary>
        [Test]
        public void RoomRankingHandlesMembersWithNullScores()
        {
            var players = JArray.Parse("[{\"id\":\"waiting\",\"gameScore\":null}," +
                "{\"id\":\"finished\",\"finished\":true,\"gameScore\":{\"achievement\":97,\"dxScore\":600}}," +
                "{\"id\":\"playing\",\"finished\":false,\"gameScore\":{\"achievement\":99,\"dxScore\":700}}]");
            var order = LanRoomPanel.OrderPlayers(players).Select(p => (string?)p["id"]).ToArray();
            Assert.That(order, Is.EqualTo(new[] { "finished", "playing", "waiting" }));
            var live = LanRoomPanel.OrderPlayers(players, finishedFirst: false).Select(p => (string?)p["id"]).ToArray();
            Assert.That(live, Is.EqualTo(new[] { "playing", "finished", "waiting" }));
        }
    }
}
