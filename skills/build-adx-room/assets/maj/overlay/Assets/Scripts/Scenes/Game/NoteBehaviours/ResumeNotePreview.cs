#nullable enable
using System.Collections.Generic;
using MajdataPlay.Rendering;
using UnityEngine;

namespace MajdataPlay.Scenes.Game.Notes.Behaviours
{
    /// <summary>Temporarily repositions the unjudged notes that are already loaded at the pause point.</summary>
    internal sealed class ResumeNotePreview
    {
        /// <summary>Stores the authored pose and layer of each affected transform.</summary>
        private readonly Dictionary<Transform, (Vector3 Position, Quaternion Rotation, Vector3 Scale, int Layer)> _poses = new();
        /// <summary>Stores the sprite properties changed by the visual preview.</summary>
        private readonly Dictionary<SpriteRenderer, (bool Enabled, Color Color, Vector2 Size)> _sprites = new();
        /// <summary>Stores visibility for note graphics drawn outside the standard sprite renderer path.</summary>
        private readonly Dictionary<RawSpriteRenderer, bool> _rawSprites = new();
        /// <summary>The other visible renderers temporarily hidden during preview.</summary>
        private readonly List<Renderer> _hidden = new();
        /// <summary>The remaining notes that can be drawn during the lead-in.</summary>
        private readonly List<NoteDrop> _notes = new();
        /// <summary>Connection lines whose notes are still unjudged.</summary>
        private readonly List<EachLineDrop> _lines = new();

        /// <summary>Captures the paused presentation and selects the unjudged notes to draw.</summary>
        public ResumeNotePreview(Component notes, Component effects, float pausedTime)
        {
            foreach (var note in notes.GetComponentsInChildren<NoteDrop>())
            {
                if (note.CanPreviewAt(pausedTime))
                {
                    note.CaptureResumePreview(this);
                    _notes.Add(note);
                }
            }
            foreach (var line in notes.GetComponentsInChildren<EachLineDrop>())
            {
                if (line.CanPreviewAt(pausedTime))
                {
                    Capture(line.transform);
                    _lines.Add(line);
                }
            }
            HideOtherRenderers(notes);
            HideOtherRenderers(effects);
        }

        /// <summary>Captures the visual state of a note or a visual owned outside its hierarchy.</summary>
        internal void Capture(Transform root)
        {
            foreach (var transform in root.GetComponentsInChildren<Transform>(true))
            {
                _poses.TryAdd(transform, (transform.localPosition, transform.localRotation,
                    transform.localScale, transform.gameObject.layer));
            }
            foreach (var sprite in root.GetComponentsInChildren<SpriteRenderer>(true))
            {
                _sprites.TryAdd(sprite, (sprite.enabled, sprite.color, sprite.size));
            }
            foreach (var sprite in root.GetComponentsInChildren<RawSpriteRenderer>(true))
            {
                _rawSprites.TryAdd(sprite, sprite.enabled);
            }
        }

        /// <summary>Hides already completed visuals and judge effects while leaving preview notes available.</summary>
        private void HideOtherRenderers(Component root)
        {
            foreach (var renderer in root.GetComponentsInChildren<Renderer>())
            {
                if (renderer.enabled && !renderer.forceRenderingOff &&
                    !(renderer is SpriteRenderer sprite && _sprites.ContainsKey(sprite)))
                {
                    renderer.forceRenderingOff = true;
                    _hidden.Add(renderer);
                }
            }
            foreach (var sprite in root.GetComponentsInChildren<RawSpriteRenderer>())
            {
                if (sprite.enabled && _rawSprites.TryAdd(sprite, true))
                {
                    sprite.enabled = false;
                }
            }
        }

        /// <summary>Draws the remaining notes at the current audio position without simulating gameplay.</summary>
        internal void Draw(float time)
        {
            foreach (var note in _notes)
            {
                note.DrawResumePreview(time);
            }
            foreach (var line in _lines)
            {
                line.DrawResumePreview(time);
            }
        }

        /// <summary>Restores the exact paused presentation before gameplay or the pause menu takes over.</summary>
        internal void Restore()
        {
            foreach (var (transform, pose) in _poses)
            {
                if (transform != null)
                {
                    transform.SetLocalPositionAndRotation(pose.Position, pose.Rotation);
                    transform.localScale = pose.Scale;
                    transform.gameObject.layer = pose.Layer;
                }
            }
            foreach (var (sprite, state) in _sprites)
            {
                if (sprite != null)
                {
                    sprite.enabled = state.Enabled;
                    sprite.color = state.Color;
                    sprite.size = state.Size;
                }
            }
            foreach (var (sprite, enabled) in _rawSprites)
            {
                if (sprite != null)
                {
                    sprite.enabled = enabled;
                }
            }
            foreach (var renderer in _hidden)
            {
                if (renderer != null)
                {
                    renderer.forceRenderingOff = false;
                }
            }
        }
    }
}
