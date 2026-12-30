using System.Diagnostics;

namespace Wedged.WinUI.Motion;

// Exact critically damped solution at display time, including on 120 Hz displays.
// Active is cleared only by Step returning the exact endpoint, even after a stalled frame.
internal struct Spring(float start, float target, float velocity, float omega = Spring.Omega)
{
    internal const float Omega = 26;
    private readonly long _startTime = Stopwatch.GetTimestamp();
    private readonly float _initialVelocity = velocity;
    public float Speed { get; private set; } = velocity;
    public bool Active { get; private set; } = true;

    public float Step(float epsilon)
    {
        if (!Active) return target;
        var t = (float)Stopwatch.GetElapsedTime(_startTime).TotalSeconds;
        var b = _initialVelocity + omega * (start - target);
        var decay = MathF.Exp(-omega * t);
        var displacement = (start - target + b * t) * decay;
        var speed = b * decay - omega * displacement;
        Active = t * omega < 13f && (Math.Abs(displacement) > epsilon || Math.Abs(speed) > 20 * epsilon);
        Speed = Active ? speed : 0;
        return Active ? target + displacement : target;
    }
}
