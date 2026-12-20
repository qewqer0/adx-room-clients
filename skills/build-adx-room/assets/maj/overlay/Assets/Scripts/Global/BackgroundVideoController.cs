using Cysharp.Threading.Tasks;
using MajdataPlay.Diagnostics;
using MajdataPlay.FFmpeg;
using UnityEngine;
using UnityEngine.Serialization;
#nullable enable
namespace MajdataPlay
{
    [DontDestroyOnLoad]
    public sealed class BackgroundVideoController : MajComponent
    {
        [SerializeField]
        private FFmpegVideoPlayer _videoPlayer = null!;
        // 背景保留普通 SpriteRenderer 绘制：不透明队列先画背景，再由 MRP 绘制 Live2D。
        // 显示/隐藏通过下面的 layer 切换完成，不再随场景切换接入 Cubism 合成 RT。
        [SerializeField]
        private SpriteRenderer _videoRenderer = null!;

        protected override void Awake()
        {
            base.Awake();
            Majdata<BackgroundVideoController>.SetAsSingleton(this);
            if (_videoPlayer == null || _videoRenderer == null)
            {
                MajDebug.LogError("Global background video references are not configured.");
            }
        }

        private void Start()
        {
#if UNITY_ANDROID && !UNITY_EDITOR
            // This loader resolves and starts the title after extraction. Never prepare the same player twice.
            if (_videoPlayer != null && _videoPlayer.TryGetComponent<Behaviours.UI.LoadVideoFromSA>(out var loader) &&
                loader.isActiveAndEnabled)
            {
                return;
            }
#endif
            UniTask.Void(async () =>
            {
                while (!MajInstances.GameManager.IsInited)
                {
                    await UniTask.Yield();
                }
#if UNITY_ANDROID && !UNITY_EDITOR
                if (_videoPlayer == null || string.IsNullOrWhiteSpace(_videoPlayer.Url))
                {
                    return;
                }
#endif
                await _videoPlayer.PrepareAsync();
                _videoPlayer.Play();
            });
        }

        public void Pause()
        {
            _videoPlayer.Pause();
        }

        public void Play()
        {
#if UNITY_ANDROID && !UNITY_EDITOR
            if (_videoPlayer == null || string.IsNullOrWhiteSpace(_videoPlayer.Url))
            {
                return;
            }
#endif
            _videoPlayer.Play();
        }

        public void Stop()
        {
            _videoPlayer.Stop();
        }

        public void Hide()
        {
            Pause();
            _videoRenderer.enabled = false;
        }

        public void Show()
        {
            _videoRenderer.enabled = true;
            Play();
        }
    }
}
