// Shared spatial deformation for pictures and rasterized text.
// Amplitude: percent of displacement axis; wavelength: percent of
// perpendicular axis. Clip-relative time keeps the animation deterministic.
struct Params {
    amplitude: f32,
    wavelength: f32,
    period: f32,
    direction: f32,
    phase: f32,
    edge: f32,
}
const WAVE_TAU: f32 = 6.28318530718;

fn wave_mirror(uv: vec2<f32>) -> vec2<f32> {
    let t = abs(uv);
    let f = t - 2.0 * floor(t * 0.5);
    return select(f, 2.0 - f, f > vec2<f32>(1.0));
}

fn effect(uv: vec2<f32>) -> vec4<f32> {
    let a = clamp(params.amplitude, 0.0, 15.0) * 0.01;
    if (a == 0.0) { return sample(uv); }
    let lambda = clamp(params.wavelength, 5.0, 200.0) * 0.01;
    let cycles = frame.clip_time / clamp(params.period, 0.05, 10.0);
    let horizontal = params.direction > 0.5;
    let axis = select(uv.x, uv.y, horizontal);
    let d = a * sin(WAVE_TAU * (axis / lambda - fract(cycles) + params.phase / 360.0));
    // Inverse mapping: source point y - d moves to output point y.
    let at = uv - select(vec2<f32>(0.0, d), vec2<f32>(d, 0.0), horizontal);
    if (params.edge > 0.5) {
        if (any(at < vec2<f32>(0.0)) || any(at > vec2<f32>(1.0))) {
            return vec4<f32>(0.0);
        }
        return sample(at);
    }
    return sample(wave_mirror(at));
}
