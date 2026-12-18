#nullable enable

namespace MajdataPlay.Scenes.Game.Notes.Slide
{
    /// <summary>Retains a parsed slide head's judgement after its pooled tap has been returned.</summary>
    internal sealed class SlideHeadJudgement
    {
        /// <summary>Gets or sets the head's final grade, or null while it has not been judged.</summary>
        internal JudgeGrade? Grade { get; set; }
    }
}
