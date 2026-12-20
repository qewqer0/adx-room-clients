#if UNITY_EDITOR
using System.Linq;
using MajdataPlay.Scenes.Game;
using MajdataPlay.Scenes.Game.Notes;
using NUnit.Framework;
using UnityEditor;
using UnityEngine;

#nullable enable
namespace MajdataPlay.Tests.Game.Notes.PlayMode
{
    /// <summary>Checks the real nested Touch sprites with the same manually stepped Animator used on Android.</summary>
    public sealed class TouchLifetimeTests
    {
        private TouchJudgeEffectDisplayer _effect = null!;
        private Renderer[] _sprites = null!;

        /// <summary>Loads the shipped controller and its children rather than emulating a finished clip.</summary>
        [SetUp]
        public void SetUp()
        {
            var template = AssetDatabase.LoadAssetAtPath<GameObject>("Assets/Prefabs/Game/Effects/TouchJudgeEffect.prefab");
            _effect = Object.Instantiate(template).GetComponent<TouchJudgeEffectDisplayer>();
            _sprites = _effect.GetComponentsInChildren<Renderer>(true);
            Assert.That(_sprites.Length, Is.GreaterThan(3));
            AssertHidden();
        }

        /// <summary>Destroys only the instance created by this test.</summary>
        [TearDown]
        public void TearDown()
        {
            if (_effect != null)
            {
                Object.DestroyImmediate(_effect.gameObject);
            }
        }

        /// <summary>Ensures stars nested below the root also stop rendering.</summary>
        private void AssertHidden()
        {
            Assert.That(_effect.Active, Is.False);
            Assert.That(_sprites.All(sprite => sprite.gameObject.layer == MajEnv.HIDDEN_LAYER), Is.True);
        }

        /// <summary>Steps all three effects at typical phone and tablet refresh rates.</summary>
        /// <param name="fps">Frames per second.</param>
        [TestCase(24), TestCase(30), TestCase(60), TestCase(90), TestCase(120), TestCase(144), TestCase(165)]
        public void TouchExpiresAtDifferentFrameRates(int fps)
        {
            foreach (var grade in new[] { JudgeGrade.Perfect, JudgeGrade.FastGreat, JudgeGrade.LateGood })
            {
                _effect.PlayEffect(new NoteJudgeResult { Grade = grade });
                _effect.AdvanceAnimation(1f / fps);
                Assert.That(_effect.Active, Is.True);
                Assert.That(_sprites.All(sprite => sprite.gameObject.layer == MajEnv.DEFAULT_LAYER), Is.True);
                for (var frame = 0; frame < fps * 0.4f; frame++)
                {
                    _effect.AdvanceAnimation(1f / fps);
                }
                AssertHidden();
            }
        }

        /// <summary>A fast retrigger gets a full lifetime. Pool reset cancels a queued trigger before its first frame.</summary>
        [Test]
        public void RetriggerPauseResetAndLongFrame()
        {
            _effect.PlayEffect(new NoteJudgeResult { Grade = JudgeGrade.Perfect });
            _effect.AdvanceAnimation(0.25f);
            _effect.Reset();
            _effect.PlayEffect(new NoteJudgeResult { Grade = JudgeGrade.FastGreat });
            _effect.AdvanceAnimation(0.12f);
            Assert.That(_effect.Active, Is.True);
            _effect.AdvanceAnimation(0f);
            _effect.AdvanceAnimation(0.24f);
            AssertHidden();
            _effect.PlayEffect(new NoteJudgeResult { Grade = JudgeGrade.LateGood });
            _effect.Reset();
            _effect.AdvanceAnimation(0.01f);
            AssertHidden();
            _effect.PlayEffect(new NoteJudgeResult { Grade = JudgeGrade.Perfect });
            _effect.AdvanceAnimation(1f);
            AssertHidden();
            _effect.PlayEffect(new NoteJudgeResult { Grade = JudgeGrade.Perfect });
            _effect.AdvanceAnimation(float.NaN);
            AssertHidden();
        }
    }
}
#endif
