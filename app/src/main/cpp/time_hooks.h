#pragma once

namespace yinetsu {

bool installTimeHooks();      // interpose clock_gettime / clock_gettime64 / gettimeofday / time
int patchNewModules();        // hook the libraries that were loaded later (no base reset)
void setTimeScale(double);    // 1.0 normal, 0.05 = 20x slower, 2.0 = 2x faster
double timeScale();
void jumpTime(double seconds);
void freezeClock(bool on);
bool clockFrozen();

/**
 * Audio clock control.
 *
 * The sound follows the speed hack: the mixer reads the same libc clocks as
 * the game logic, so a scaled clock also speeds the sound up.
 *
 * setAudioSync(false) keeps a DEDICATED audio library (FMOD, OpenAL, Oboe,
 * ...) on the real clock while the game logic runs fast. Unity keeps its
 * mixer inside libunity.so, which also carries the main loop, so that one is
 * never unscaled.
 */
void setAudioSync(bool on);
bool audioSync();
int audioClockModules();      // dedicated audio libraries that were hooked
bool artClockHooked();        // true: the ART runtime (Java game) was hooked

} // namespace yinetsu
