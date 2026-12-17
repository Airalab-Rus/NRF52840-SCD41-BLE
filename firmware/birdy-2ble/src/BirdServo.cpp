#include "BirdServo.h"
#include <Servo.h>

/** Серво (nRF52840): угол -100..100 % -> BIRDY_SERVO_US_MIN..MAX, плавный ход в tick().
 *
 * ВАЖНО: 1000..3000 мкс (как было раньше) выходит за рабочий диапазон обычного
 * серво (500..2500): на +100 % оно упиралось в ограничитель и гудело без движения. */
#ifndef BIRDY_SERVO_US_MIN
#define BIRDY_SERVO_US_MIN 500L
#endif
#ifndef BIRDY_SERVO_US_MAX
#define BIRDY_SERVO_US_MAX 2500L
#endif

/* -100..100 % -> мкс (центр = середина диапазона) */
static long percentToUs(int percent) {
  if (percent < -100) percent = -100;
  if (percent > 100) percent = 100;
  const long span = BIRDY_SERVO_US_MAX - BIRDY_SERVO_US_MIN;
  return BIRDY_SERVO_US_MIN + ((long)(percent + 100) * span) / 200L;
}
static Servo birdyServo;
static bool _attached = false;

/* Плавный ход: smootherstep (6t^5-15t^4+10t^3) — плавный разгон И плавное
 * торможение, без рывка в начале и конце (C2-непрерывность). */
static float smootherstep(float t) {
  if (t <= 0.0f) return 0.0f;
  if (t >= 1.0f) return 1.0f;
  return t * t * t * (t * (t * 6.0f - 15.0f) + 10.0f);
}

/* Сколько держать позицию после хода, прежде чем снять импульсы (мс).
 * 0 = не отпускать (серво всё время удерживает момент). */
#ifndef BIRDY_SERVO_HOLD_MS
#define BIRDY_SERVO_HOLD_MS 3000U
#endif

static void servoAttach(void) {
  if (_attached) return;
  birdyServo.attach(BIRDY_SERVO_PIN);
  _attached = true;
  Serial.println("[birdy] servo: импульсы ВКЛ");
}

static void servoDetach(void) {
  if (!_attached) return;
  birdyServo.detach();
  _attached = false;
  Serial.println("[birdy] servo: импульсы ВЫКЛ (удержание 0 мА)");
}

float BirdServo::easeInOut(float t) {
  return smootherstep(t);
}

float BirdServo::moveProgress() const {
  if (!_moving || _transitionMs == 0) {
    return _moving ? 0.0f : 1.0f;
  }
  const uint32_t elapsed = millis() - _moveStartMs;
  if (elapsed >= _transitionMs) return 1.0f;
  return (float)elapsed / (float)_transitionMs;
}

void BirdServo::begin() {
  _detachAtMs = 0;
  _transitionMs = (uint32_t)birdyDefaultSettings().transitionSec * 1000U;
  _currentPercent = 0;
  _startPercent = 0;
  _targetPercent = 0;
  _moveStartMs = 0;
  _moving = false;
  servoAttach();
  snapTo(0);
  Serial.printf("[birdy] servo begin: pin=%d transition=%u ms\n",
                (int)BIRDY_SERVO_PIN, (unsigned)_transitionMs);
}

void BirdServo::setTransitionMs(uint32_t ms) {
  if (ms == _transitionMs) return;
  _transitionMs = ms;
  if (_moving && ms > 0) {
    const uint32_t elapsed = millis() - _moveStartMs;
    if (elapsed < ms) _moveStartMs = millis() - elapsed;
  }
}

/* Если импульсы сняты — включаем и сначала возвращаем текущую позицию,
 * чтобы серво не рвануло из «повисшего» положения. */
void BirdServo::prepareMove(void) {
  if (_attached) return;
  servoAttach();
  const long micro = percentToUs(_currentPercent);
  birdyServo.writeMicroseconds((int)micro);
  delay(60);
}

void BirdServo::applyPercent(int percent) {
  if (percent < -100) percent = -100;
  if (percent > 100) percent = 100;
  const long micro = percentToUs(percent);
  if (!_attached) servoAttach();   /* свип/снап после detach */
  birdyServo.writeMicroseconds((int)micro);
}

void BirdServo::snapTo(int percent) {
  if (percent < -100) percent = -100;
  if (percent > 100) percent = 100;
  _currentPercent = percent;
  _startPercent = percent;
  _targetPercent = percent;
  _moving = false;
  applyPercent(percent);
}

void BirdServo::startMoveTo(int percent) {
  if (percent < -100) percent = -100;
  if (percent > 100) percent = 100;
  if (percent == _currentPercent && percent == _targetPercent && !_moving) return;
  if (percent == _targetPercent && _moving) return;

  _startPercent = _currentPercent;
  _targetPercent = percent;
  _moveStartMs = millis();

  if (_transitionMs == 0) {
    Serial.printf("[birdy] servo %d%% -> %d%% (instant)\n", _currentPercent, percent);
    snapTo(percent);
    return;
  }
  _moving = true;
  Serial.printf("[birdy] servo %d%% -> %d%% за %u ms (ease)\n",
                _startPercent, _targetPercent, (unsigned)_transitionMs);
}

void BirdServo::writePercent(int percent) {
  startMoveTo(percent);
}

void BirdServo::redirectMoveTo(int percent) {
  if (percent < -100) percent = -100;
  if (percent > 100) percent = 100;
  if (percent == _targetPercent && _moving) return;
  _startPercent = _currentPercent;
  _targetPercent = percent;
  _moveStartMs = millis();
  if (_transitionMs == 0) {
    snapTo(percent);
    return;
  }
  prepareMove();
  _detachAtMs = 0;
  _moving = true;
  Serial.printf("[birdy] servo redirect %d%% -> %d%% за %u ms (ease)\n",
                _startPercent, _targetPercent, (unsigned)_transitionMs);
}

void BirdServo::tick() {
  /* пора снять импульсы? */
  if (!_moving && _detachAtMs != 0 && (int32_t)(millis() - _detachAtMs) >= 0) {
    _detachAtMs = 0;
    servoDetach();
  }

  if (!_moving) return;

  const uint32_t elapsed = millis() - _moveStartMs;
  if (elapsed >= _transitionMs) {
    snapTo(_targetPercent);
    _detachAtMs = millis() + BIRDY_SERVO_HOLD_MS; /* подержали — отпустим */
    return;
  }
  const float t = easeInOut((float)elapsed / (float)_transitionMs);
  const int delta = _targetPercent - _startPercent;
  const int p = _startPercent + (int)(delta * t);
  _currentPercent = p;
  applyPercent(p);
}
