#nullable enable
using Cysharp.Threading.Tasks;
using MajdataPlay.Extensions;
using MajdataPlay.IO;
using TMPro;
using UnityEngine;
using UnityEngine.Events;
using UnityEngine.SceneManagement;
using UnityEngine.UI;

namespace MajdataPlay.Scenes.Game
{
    /// <summary>Provides the scene-local touch controls for pausing and leaving a run.</summary>
    internal sealed class MobilePauseMenu : MonoBehaviour
    {
        /// <summary>The shared text color of the pause card.</summary>
        private static readonly Color s_ink = new Color32(48, 68, 87, 255);
        /// <summary>The backdrop color while the pause actions are visible.</summary>
        private static readonly Color s_pauseShade = new Color32(15, 24, 39, 162);
        /// <summary>The idle pause button and its color while waiting for confirmation.</summary>
        private static readonly Color s_pauseIdle = new Color32(237, 245, 251, 255);
        private static readonly Color s_pauseArmed = new Color32(178, 211, 239, 255);
        /// <summary>The time allowed between taps, measured independently of gameplay time.</summary>
        private const double PauseTapWindowSeconds = 0.5;

        /// <summary>The gameplay manager that owns media and timing.</summary>
        private GamePlayManager _game = null!;
        /// <summary>The screen-space canvas that keeps pause controls above the playfield mask.</summary>
        private Canvas _canvas = null!;
        /// <summary>The bounds for positioning the pause button within the safe area.</summary>
        private RectTransform _safeFrame = null!;
        /// <summary>The touch target shown during gameplay.</summary>
        private RectTransform _pauseButton = null!;
        /// <summary>The pause button fill, used for feedback after the first tap.</summary>
        private Image _pauseButtonFill = null!;
        /// <summary>The unscaled time of the first tap, if a second tap is expected.</summary>
        private double? _firstPauseTap;
        /// <summary>The raycast-blocking modal shown while gameplay is paused.</summary>
        private RectTransform _modal = null!;
        /// <summary>The shade shown while the pause actions are on screen.</summary>
        private Image _shade = null!;
        /// <summary>The floating card centered on the current playfield.</summary>
        private RectTransform _card = null!;

        /// <summary>Builds the mobile controls using the gameplay scene's material and font.</summary>
        /// <param name="game">The gameplay manager to control.</param>
        /// <param name="rounded">The shared rounded card material.</param>
        /// <param name="font">The font used for chart titles in this scene.</param>
        /// <param name="songTitle">The chart title displayed on the pause card.</param>
        /// <returns>The new scene-local controller.</returns>
        internal static MobilePauseMenu Create(GamePlayManager game, Material? rounded, TMP_FontAsset font, string songTitle)
        {
            var root = new GameObject("Mobile Pause Canvas", typeof(RectTransform), typeof(Canvas),
                typeof(GraphicRaycaster), typeof(MobilePauseMenu));
            SceneManager.MoveGameObjectToScene(root, game.gameObject.scene);
            var menu = root.GetComponent<MobilePauseMenu>();
            menu._game = game;
            menu._canvas = root.GetComponent<Canvas>();
            menu._canvas.renderMode = RenderMode.ScreenSpaceOverlay;
            menu._canvas.sortingOrder = 20;

            var parent = (RectTransform)root.transform;
            menu._safeFrame = CreateRect("Safe Area", parent, Vector2.zero, Vector2.zero);
            menu._pauseButton = AddButton("Pause", menu._safeFrame, Vector2.zero, new Vector2(74f, 74f),
                s_pauseIdle, rounded, menu.OnPauseTapped);
            menu._pauseButtonFill = menu._pauseButton.GetComponent<Image>();
            AddImage("Pause Left", menu._pauseButton, new Vector2(-9f, 0f), new Vector2(7f, 25f), s_ink);
            AddImage("Pause Right", menu._pauseButton, new Vector2(9f, 0f), new Vector2(7f, 25f), s_ink);

            var shade = AddImage("Pause Shade", parent, Vector2.zero, Vector2.zero, s_pauseShade);
            menu._shade = shade;
            shade.raycastTarget = true;
            menu._modal = shade.rectTransform;
            menu._modal.anchorMin = Vector2.zero;
            menu._modal.anchorMax = Vector2.one;
            menu._modal.offsetMin = Vector2.zero;
            menu._modal.offsetMax = Vector2.zero;

            menu._card = AddImage("Pause Card", menu._modal, Vector2.zero, new Vector2(448f, 370f),
                new Color32(244, 249, 254, 255), rounded).rectTransform;
            var heading = AddText("Heading", menu._card, new Vector2(0f, 128f), new Vector2(390f, 108f),
                "MAJTEXT_GAME_PAUSED".i18n(), font, 39f, s_ink);
            heading.overflowMode = TextOverflowModes.Overflow;
            AddText("Song Title", menu._card, new Vector2(0f, 82f), new Vector2(376f, 36f),
                songTitle, font, 23f, new Color32(92, 112, 130, 255));
            menu.AddAction("Continue", "MAJTEXT_GAME_PAUSE_CONTINUE".i18n(), 19f,
                new Color32(82, 134, 183, 255), Color.white, rounded, font, game.BeginResumeLeadIn);
            menu.AddAction("Restart", "MAJTEXT_GAME_PAUSE_RESTART".i18n(), -56f,
                new Color32(224, 236, 247, 255), s_ink, rounded, font, () => game.FastRetry().Forget());
            menu.AddAction("Exit", "MAJTEXT_GAME_PAUSE_EXIT".i18n(), -131f,
                new Color32(247, 231, 232, 255), new Color32(117, 60, 68, 255), rounded, font,
                () => game.SkipTrack(quickReturn: true).Forget());

            // The transparent lead-in shield blocks other controls but leaves the pause button tappable.
            menu._safeFrame.SetAsLastSibling();
            menu._modal.gameObject.SetActive(false);
            menu._pauseButton.gameObject.SetActive(false);
            ScreenTouchMapper.OverlayCapturesPointer = menu.CapturesPointer;
            return menu;
        }

        /// <summary>Pauses on a confirmed touch gesture, including during the resume lead-in.</summary>
        private void OnPauseTapped()
        {
            if (_game.CanPause && ConsumePauseTap(MajEnv.UserSettings.Touch.RequireDoubleTapToPause,
                    Time.unscaledTimeAsDouble, ref _firstPauseTap))
            {
                _game.PauseGameplay();
            }
        }

        /// <summary>Checks whether a pause tap completes the configured gesture.</summary>
        /// <param name="requireDoubleTap">Whether confirmation with a second tap is enabled.</param>
        /// <param name="now">The current unscaled time in seconds.</param>
        /// <param name="firstTap">The pending first tap, updated or consumed by this call.</param>
        /// <returns>Whether the gameplay pause action should run now.</returns>
        internal static bool ConsumePauseTap(bool requireDoubleTap, double now, ref double? firstTap)
        {
            if (!requireDoubleTap || (firstTap.HasValue && now - firstTap.Value <= PauseTapWindowSeconds))
            {
                firstTap = null;
                return true;
            }
            firstTap = now;
            return false;
        }

        private void OnApplicationPause(bool paused)
        {
            if (paused)
            {
                _firstPauseTap = null;
            }
        }

        private void OnDestroy()
        {
            if (ScreenTouchMapper.OverlayCapturesPointer == CapturesPointer)
            {
                ScreenTouchMapper.OverlayCapturesPointer = null;
            }
        }

        /// <summary>Routes touches on the pause overlay to its controls before gameplay checks the outer ring.</summary>
        /// <param name="position">The screen position of the pointer.</param>
        /// <returns>Whether the pause overlay owns the pointer.</returns>
        private bool CapturesPointer(Vector2 position)
        {
            return _modal.gameObject.activeSelf || (_pauseButton.gameObject.activeSelf &&
                RectTransformUtility.RectangleContainsScreenPoint(_pauseButton, position));
        }

        private void LateUpdate()
        {
            if (_game.IsResumeLeadInActive)
            {
                _game.UpdateResumeLeadIn();
            }

            var safe = Screen.safeArea;
            var screen = new Vector2(Screen.width, Screen.height);
            if (screen.x <= 0f || screen.y <= 0f)
            {
                return;
            }
            if (safe.width <= 0f || safe.height <= 0f)
            {
                safe = new Rect(Vector2.zero, screen);
            }
            _canvas.scaleFactor = Mathf.Max(1f / 16f, Mathf.Min(safe.width, safe.height) / 900f);
            _safeFrame.anchorMin = safe.min / screen;
            _safeFrame.anchorMax = safe.max / screen;
            var landscape = safe.width >= safe.height;
            _pauseButton.anchorMin = _pauseButton.anchorMax = new Vector2(1f, landscape ? 1f : 0f);
            _pauseButton.anchoredPosition = new Vector2(-58f, landscape ? -58f : 58f);

            var canPause = _game.CanPause;
            var isPaused = canPause && _game.IsPaused;
            var showMenu = isPaused && !_game.IsResumeLeadInActive;
            _pauseButton.gameObject.SetActive(canPause && !showMenu);
            if (!canPause || showMenu || Time.unscaledTimeAsDouble - _firstPauseTap > PauseTapWindowSeconds)
            {
                _firstPauseTap = null;
            }
            _pauseButtonFill.color = _firstPauseTap.HasValue ? s_pauseArmed : s_pauseIdle;
            _modal.gameObject.SetActive(isPaused);
            _card.gameObject.SetActive(showMenu);
            _shade.color = showMenu ? s_pauseShade : Color.clear;
            if (!showMenu)
            {
                return;
            }

            var provider = Majdata<ScreenPosCanvasLayoutProvider>.Instance;
            var center = safe.center / screen;
            if (provider != null && provider.HasLayout)
            {
                var layout = provider.Layout;
                center = layout.MainDisplayPosition / layout.CanvasSize + new Vector2(0.5f, 0f);
            }
            var halfCard = _card.sizeDelta * (_canvas.scaleFactor * 0.5f);
            center.x = Mathf.Clamp(center.x, (safe.xMin + halfCard.x) / screen.x, (safe.xMax - halfCard.x) / screen.x);
            center.y = Mathf.Clamp(center.y, (safe.yMin + halfCard.y) / screen.y, (safe.yMax - halfCard.y) / screen.y);
            _card.anchorMin = _card.anchorMax = center;
        }

        /// <summary>Adds a full-width localized button to the card.</summary>
        private void AddAction(string name, string label, float position, Color fill, Color ink,
            Material? material, TMP_FontAsset font, UnityAction callback)
        {
            var button = AddButton(name, _card, new Vector2(0f, position), new Vector2(360f, 58f),
                fill, material, callback);
            AddText("Label", button, Vector2.zero, new Vector2(340f, 52f), label, font, 28f, ink);
        }

        /// <summary>Creates a centered rectangle under the given UI parent.</summary>
        private static RectTransform CreateRect(string name, RectTransform parent, Vector2 position, Vector2 size)
        {
            var rect = (RectTransform)new GameObject(name, typeof(RectTransform)).transform;
            rect.SetParent(parent, false);
            rect.sizeDelta = size;
            rect.anchoredPosition = position;
            return rect;
        }

        /// <summary>Adds a colored surface that is non-interactive by default.</summary>
        private static Image AddImage(string name, RectTransform parent, Vector2 position, Vector2 size,
            Color color, Material? material = null)
        {
            var image = CreateRect(name, parent, position, size).gameObject.AddComponent<Image>();
            image.raycastTarget = false;
            image.color = color;
            if (material != null)
            {
                image.material = material;
            }
            return image;
        }

        /// <summary>Creates a touch button with feedback and without keyboard navigation.</summary>
        private static RectTransform AddButton(string name, RectTransform parent, Vector2 position, Vector2 size,
            Color color, Material? material, UnityAction callback)
        {
            var image = AddImage(name, parent, position, size, color, material);
            image.raycastTarget = true;
            var button = image.gameObject.AddComponent<Button>();
            button.targetGraphic = image;
            button.navigation = new Navigation { mode = Navigation.Mode.None };
            button.onClick.AddListener(callback);
            return image.rectTransform;
        }

        /// <summary>Adds readable single-line text without intercepting taps on its parent.</summary>
        private static TMP_Text AddText(string name, RectTransform parent, Vector2 position, Vector2 size,
            string value, TMP_FontAsset font, float fontSize, Color color)
        {
            var text = CreateRect(name, parent, position, size).gameObject.AddComponent<TextMeshProUGUI>();
            text.raycastTarget = false;
            text.font = font;
            text.fontSize = fontSize;
            text.color = color;
            text.alignment = TextAlignmentOptions.Center;
            text.textWrappingMode = TextWrappingModes.NoWrap;
            text.overflowMode = TextOverflowModes.Ellipsis;
            text.richText = false;
            text.text = value;
            return text;
        }
    }
}
