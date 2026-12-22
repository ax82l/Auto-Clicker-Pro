# Script language reference

`# comment` · numbers can be `540`, `$var` or `($a + 10)` (also `$a*2+10` without spaces).

## Gestures
tap x y [ms] · hold x y ms · swipe x1 y1 x2 y2 ms · arc x1 y1 x2 y2 bend % ms · bezier x1 y1 cx cy x2 y2 ms
path ms / x y lines / end · circle cx cy r ms · rect x y w h ms · pinch cx cy r1 r2 ms [angle]
rotate cx cy r fromDeg toDeg ms · write "TEXT" x y height ms
multi [ms] ... end  — any gestures inside run together, each with its own duration, multi waits for the longest
(`finger x1 y1 x2 y2` lines use the multi ms). Needs Touch: Auto (raw events).

## Precise recordings
`trace speed N panel maxX maxY screen w h rotation` ... `end`, one event per line:
`microseconds finger D|M|U rawX rawY` (and `microseconds R rotation` if the screen turned).
N is a percentage that scales time only. Coordinates are raw panel units, so `jitter` does not apply.
Needs Touch: Auto. Menu ⋮ → Record mode chooses Precise (default) or Simple (editable taps and swipes).

## Device
key back|home|recents|enter|menu|power|volup|voldown|delete|tab|<code> · text "typed text with $var"

## Variables and math
set n 5 · set n = $a * 2 + 10 · add/sub/mul/div/mod n v · random n min max · wait ms | min..max · jitter px

## Control
repeat N|forever ... end · while COND ... end · if COND ... [else ...] end · break · continue · stop
def name p1 p2 ... end (top level) · call name v1 v2 · include scriptname (imports its defs)

## Conditions
$a < 5 · ($a + 1) >= $b · pixel x y #RRGGBB [tol N] · find image sim 90 [area x y w h] · findcolor #RRGGBB [tol N] [area x y w h] · not ...
After find / findcolor succeed: found_x, found_y hold the match center.

## Screen reading
read name x y w h — OCR, stores the first number found in `name` (-1 if none).

## App features
Menu ⋮: Preview whole script · Templates · Capture template · Record touches · Schedules · Run log · Floating panel · Touch mode · Record mode.
Menu ⋮ → Benchmark: graded timing, accuracy and search tests. Run log: levels Off / Normal / Detailed / Diagnostic.
While a script runs, a percentage and time left (or loop count and elapsed time) is shown.
Floating panel: run/stop · record · capture template · open app · move · close.
Fit shows the whole script; press again for 100 %.
