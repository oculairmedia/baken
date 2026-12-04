------------------------------ MODULE MascotGaze ------------------------------
EXTENDS Naturals
(***************************************************************************
Bounded abstraction of who owns the mascot's look: the discrete arbitration in
android-compose/avatar/core/.../gaze/GazeOwnership.kt (GazeArbiter.owner and
GazeArbiter.pointerArmed) as GazeDirector drives it each tick. NOT the continuous motion:
eyes, head spring and fixation slots are left to the Kotlin property tests.

Owners, highest priority first (same names as GazeOwner):
  SCENE     a seat hand-off or the greeting scene's lead, for LeadTicks
  POINTER   the hand moved near (fresh) while the pointer is armed
  REACTION  a reaction's cued dwell, for CueTicks
  WORK      the at-work content look (an input: the agent's state)
  REST      the resting plan
The pointer's interest decays while it owns the look and recovers otherwise; it disarms at
Floor and re-arms at Rearm.

What each config models:
  main   Fixed=FALSE: the code before this change. Re-arm one step above the floor (no band),
         and phantom moves: the mascot's own travel, or another surface's viewpoint of the same
         entry, read as the hand moving, renewing a demand with no input.
  fixed  Fixed=TRUE: re-arm only at full interest, moves counted in window pixels from one
         surface. Break mutations (able-to-fail.sh) put each defect back on its own.
Expected results (main / fixed):
  NoPingPong            FAIL / PASS  a habituated pointer takes the look back only after a full recovery
  OwnerChangeJustified  FAIL / PASS  every owner change is an input or a timer (expiry, re-arm)
  Quiescence            FAIL / PASS  once inputs stop, the owner settles: no input-free ping-pong
Run ./check.sh, ./able-to-fail.sh.
***************************************************************************)

CONSTANTS Fixed, Break

Full == 3
Floor == 1
RestoreTicks == Full - Floor
FreshTicks == 2
LeadTicks == 1
CueTicks == 1
MaxEvents == 3
Cap == 3
Owners == {"SCENE", "POINTER", "REACTION", "WORK", "REST"}

Rearm == IF Fixed /\ "noBand" \notin Break THEN Full ELSE Floor + 1
Phantom == ~Fixed \/ "phantom" \in Break

VARIABLES events, near, moving, work, fresh, scene, reaction, interest, armed, owner, cool, last
vars == <<events, near, moving, work, fresh, scene, reaction, interest, armed, owner, cool, last>>

Min(a, b) == IF a < b THEN a ELSE b
Max(a, b) == IF a > b THEN a ELSE b

PointerClaim(n, f, a) == n /\ f > 0 /\ a

\* GazeArbiter.owner
Arbitrate(s, p, r, w) ==
    IF s THEN "SCENE"
    ELSE IF p THEN "POINTER"
    ELSE IF r THEN "REACTION"
    ELSE IF w THEN "WORK"
    ELSE "REST"

\* GazeArbiter.pointerArmed
Armed(was, i) == IF was THEN i > Floor ELSE i >= Rearm

TypeOK ==
    /\ events \in 0..MaxEvents
    /\ near \in BOOLEAN
    /\ moving \in BOOLEAN
    /\ work \in BOOLEAN
    /\ fresh \in 0..FreshTicks
    /\ scene \in 0..LeadTicks
    /\ reaction \in 0..CueTicks
    /\ interest \in 0..Full
    /\ armed \in BOOLEAN
    /\ owner \in Owners
    /\ cool \in 0..Cap
    /\ last \in {"init", "input", "tick"}

Init ==
    /\ events = MaxEvents
    /\ near \in BOOLEAN
    /\ moving = FALSE
    /\ work \in BOOLEAN
    /\ fresh = 0
    /\ scene = 0
    /\ reaction = 0
    /\ interest = Full
    /\ armed = TRUE
    /\ owner = Arbitrate(FALSE, FALSE, FALSE, work)
    /\ cool = Cap
    /\ last = "init"

(* One input event: the hand comes near or leaves, starts or stops moving, or moves once (mv);
   the agent starts or stops working; a scene look or a reaction cue starts. *)
Input ==
    /\ events > 0
    /\ \E n, m, w, mv \in BOOLEAN, s \in {scene, LeadTicks}, r \in {reaction, CueTicks} :
        LET f == IF mv \/ m THEN FreshTicks ELSE fresh
        IN /\ <<n, m, w, mv, s, r>> # <<near, moving, work, FALSE, scene, reaction>>
           /\ events' = events - 1
           /\ near' = n
           /\ moving' = m
           /\ work' = w
           /\ scene' = s
           /\ reaction' = r
           /\ fresh' = f
           /\ owner' = Arbitrate(s > 0, PointerClaim(n, f, armed), r > 0, w)
           /\ last' = "input"
           /\ UNCHANGED <<interest, armed, cool>>

(* One frame: habituation, the pointer's arm, the demand, lead and cue timers, then arbitration.
   cool counts frames since the pointer last lost the look by disarming. *)
Tick ==
    LET i == IF owner = "POINTER" THEN Max(interest - 1, 0) ELSE Min(interest + 1, Full)
        a == Armed(armed, i)
        f == IF moving \/ (Phantom /\ near) THEN FreshTicks ELSE Max(fresh - 1, 0)
        s == Max(scene - 1, 0)
        r == Max(reaction - 1, 0)
        o == Arbitrate(s > 0, PointerClaim(near, f, a), r > 0, work)
    IN /\ interest' = i
       /\ armed' = a
       /\ fresh' = f
       /\ scene' = s
       /\ reaction' = r
       /\ owner' = o
       /\ cool' = IF owner = "POINTER" /\ o # "POINTER" /\ ~a THEN 0 ELSE Min(cool + 1, Cap)
       /\ last' = "tick"
       /\ UNCHANGED <<events, near, moving, work>>

Next == Input \/ Tick

Spec == Init /\ [][Next]_vars /\ WF_vars(Tick)

\* A pointer that lost the look by habituating takes it back only after a full recovery.
NoPingPong == [][(owner' = "POINTER" /\ owner # "POINTER") => cool' >= RestoreTicks]_vars

Expired ==
    \/ fresh > 0 /\ fresh' = 0
    \/ scene > 0 /\ scene' = 0
    \/ reaction > 0 /\ reaction' = 0
    \/ armed # armed'

\* Every owner change is caused by an input event or by a timer (an expiry or the pointer's arm).
OwnerChangeJustified == [][owner' # owner => (last' = "input" \/ Expired)]_vars

\* Once the inputs stop (no events left, the hand still), the owner eventually stops changing.
InputsStopped == events = 0 /\ ~moving
Quiescence == <>[]InputsStopped => <>[][UNCHANGED owner]_vars
=============================================================================
