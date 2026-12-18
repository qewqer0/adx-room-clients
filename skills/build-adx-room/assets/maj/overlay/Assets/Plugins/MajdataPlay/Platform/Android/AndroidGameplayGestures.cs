#if UNITY_ANDROID && !UNITY_EDITOR
#nullable enable
using System;
using MajdataPlay.Diagnostics;
using MajdataPlay.Platform.Android.Runtime;
using MajdataPlay.Platform.Android.Runtime.Bindings.Android.View;
using MajdataPlay.Platform.Android.Runtime.Bindings.Java.Util;
using UnityEngine;
using AndroidRect = MajdataPlay.Platform.Android.Runtime.Bindings.Android.Graphics.Rect;
using View = MajdataPlay.Platform.Android.Runtime.Bindings.Android.View.View;

namespace MajdataPlay.Platform.Android
{
    /// <summary>Changes Android's window gesture and system bar policy for a gameplay scene.</summary>
    public static class AndroidGameplayGestures
    {
        /// <summary>The policy to restore on leaving gameplay, accessed only on Android's UI thread.</summary>
        private static WindowState? s_previous;

        /// <summary>Posts a gameplay policy change to Android's UI thread.</summary>
        /// <param name="isPlaying">
        /// True hides the bars in immersive mode, false shows the bars and allows gestures, and null restores the window.
        /// </param>
        public static void SetMode(bool? isPlaying)
        {
            try
            {
                using var activity = AndroidRuntime.CurrentActivity;
                activity.RunOnUiThread(new AndroidJavaRunnable(() => ApplyMode(isPlaying)));
            }
            catch (Exception ex)
            {
                using var javaException = ex as JavaInvocationException;
                MajDebug.LogWarning(nameof(AndroidGameplayGestures), ex.Message);
            }
        }

        /// <summary>Applies or restores the Android window policy.</summary>
        /// <param name="isPlaying">The gameplay policy, or null to restore the original state.</param>
        private static void ApplyMode(bool? isPlaying)
        {
            try
            {
                using var activity = AndroidRuntime.CurrentActivity;
                using var window = activity.GetWindow();
                using var decor = window?.GetDecorView();
                if (window is null || decor is null)
                {
                    return;
                }
                var sdk = AndroidRuntime.SdkVersion;
                using var controller = sdk >= 30 ? window.GetInsetsController() : null;
                if (!isPlaying.HasValue)
                {
                    var previous = s_previous;
                    s_previous = null;
                    using (previous)
                    {
                        previous?.Restore(window, decor, controller);
                    }
                    return;
                }

                s_previous ??= new WindowState(window, decor, controller, sdk);
                var playing = isPlaying.Value;
                if (playing)
                {
                    // Keep the status bar hidden while the window manager attaches the insets controller.
                    window.AddFlags(WindowManager.LayoutParams.FlagFullscreen);
                }
                else
                {
                    window.ClearFlags(WindowManager.LayoutParams.FlagFullscreen);
                }
                if (controller is not null)
                {
                    var bars = WindowInsets.Type.StatusBars() | WindowInsets.Type.NavigationBars();
                    if (playing)
                    {
                        controller.SetSystemBarsBehavior(WindowInsetsController.BehaviorShowTransientBarsBySwipe);
                        controller.Hide(bars);
                    }
                    else
                    {
                        controller.SetSystemBarsBehavior(s_previous.Behavior);
                        controller.Show(bars);
                    }
                }
                else
                {
                    var hideFlags = View.SystemUiFlagFullscreen | View.SystemUiFlagHideNavigation |
                        View.SystemUiFlagImmersive | View.SystemUiFlagImmersiveSticky;
                    var flags = s_previous.Visibility & ~hideFlags;
                    if (playing)
                    {
                        flags |= View.SystemUiFlagFullscreen | View.SystemUiFlagHideNavigation | View.SystemUiFlagImmersiveSticky;
                    }
                    decor.SetSystemUiVisibility(flags | View.SystemUiFlagLayoutStable |
                        View.SystemUiFlagLayoutFullscreen | View.SystemUiFlagLayoutHideNavigation);
                }
                if (sdk >= 29)
                {
                    ApplyGestureExclusions(window, decor, playing);
                }
                MajDebug.LogDebug(nameof(AndroidGameplayGestures), playing ? "Playing window policy applied." : "Paused window policy applied.");
            }
            catch (Exception ex)
            {
                using var javaException = ex as JavaInvocationException;
                MajDebug.LogWarning(nameof(AndroidGameplayGestures), ex.Message);
            }
        }

        /// <summary>Offers the horizontal touch edges to gameplay where Android permits gesture exclusion.</summary>
        /// <param name="window">The activity window receiving the exclusion rectangles.</param>
        /// <param name="decor">The view supplying the current window dimensions and insets.</param>
        /// <param name="playing">Whether the left and right edges should be excluded.</param>
        private static void ApplyGestureExclusions(Window window, View decor, bool playing)
        {
            using var rectangles = new ArrayList();
            if (playing)
            {
                using var insets = decor.GetRootWindowInsets();
                using var gestures = insets?.GetSystemGestureInsets();
                using var mandatory = insets?.GetMandatorySystemGestureInsets();
                var width = decor.GetWidth();
                var top = mandatory?.Top ?? 0;
                var bottom = decor.GetHeight() - (mandatory?.Bottom ?? 0);
                if (gestures is not null && width > 0 && top < bottom)
                {
                    if (gestures.Left > 0)
                    {
                        using var left = new AndroidRect(0, top, gestures.Left, bottom);
                        ((IList)rectangles).Add(0, left);
                    }
                    if (gestures.Right > 0)
                    {
                        using var right = new AndroidRect(width - gestures.Right, top, width, bottom);
                        ((IList)rectangles).Add(0, right);
                    }
                }
            }
            window.SetSystemGestureExclusionRects(rectangles);
        }

        /// <summary>Retains the Unity window settings that predate gameplay.</summary>
        private sealed class WindowState : IDisposable
        {
            /// <summary>The previous legacy view visibility flags.</summary>
            internal int Visibility { get; }
            /// <summary>The previous behavior for swipes while the bars are hidden.</summary>
            internal int Behavior { get; }
            /// <summary>Whether the status bar was hidden using a window flag.</summary>
            private readonly bool _fullscreen;
            /// <summary>The modern status and navigation bar types visible before gameplay.</summary>
            private readonly int _visibleBars;
            /// <summary>The original gesture exclusions, if the SDK supports them.</summary>
            private readonly IList? _exclusions;

            /// <summary>Captures the activity's existing bar and gesture settings.</summary>
            /// <param name="window">The activity window.</param>
            /// <param name="decor">The window decor view.</param>
            /// <param name="controller">The modern controller, when available.</param>
            /// <param name="sdk">The Android SDK running on the device.</param>
            internal WindowState(Window window, View decor, IWindowInsetsController? controller, int sdk)
            {
                Visibility = decor.GetSystemUiVisibility();
                using var attributes = window.GetAttributes();
                _fullscreen = ((attributes?.Flags ?? 0) & WindowManager.LayoutParams.FlagFullscreen) != 0;
                if (controller is not null)
                {
                    Behavior = controller.GetSystemBarsBehavior();
                    using var insets = decor.GetRootWindowInsets();
                    var status = WindowInsets.Type.StatusBars();
                    var navigation = WindowInsets.Type.NavigationBars();
                    if (insets?.IsVisible(status) ?? (!_fullscreen && (Visibility & View.SystemUiFlagFullscreen) == 0))
                    {
                        _visibleBars |= status;
                    }
                    if (insets?.IsVisible(navigation) ?? ((Visibility & View.SystemUiFlagHideNavigation) == 0))
                    {
                        _visibleBars |= navigation;
                    }
                }
                if (sdk >= 29)
                {
                    _exclusions = window.GetSystemGestureExclusionRects();
                }
            }

            /// <summary>Restores only the window policies managed by the gameplay scene.</summary>
            /// <param name="window">The activity window to restore.</param>
            /// <param name="decor">The decor view whose legacy visibility may be restored.</param>
            /// <param name="controller">The modern controller, when available.</param>
            internal void Restore(Window window, View decor, IWindowInsetsController? controller)
            {
                if (_fullscreen)
                {
                    window.AddFlags(WindowManager.LayoutParams.FlagFullscreen);
                }
                else
                {
                    window.ClearFlags(WindowManager.LayoutParams.FlagFullscreen);
                }
                if (controller is not null)
                {
                    var bars = WindowInsets.Type.StatusBars() | WindowInsets.Type.NavigationBars();
                    controller.SetSystemBarsBehavior(Behavior);
                    if (_visibleBars != 0)
                    {
                        controller.Show(_visibleBars);
                    }
                    if ((_visibleBars & bars) != bars)
                    {
                        controller.Hide(bars & ~_visibleBars);
                    }
                }
                else
                {
                    decor.SetSystemUiVisibility(Visibility);
                }
                if (_exclusions is not null)
                {
                    window.SetSystemGestureExclusionRects(_exclusions);
                }
            }

            /// <summary>Releases the retained Java reference to the original gesture exclusions.</summary>
            public void Dispose()
            {
                _exclusions?.Dispose();
            }
        }
    }
}
#endif
