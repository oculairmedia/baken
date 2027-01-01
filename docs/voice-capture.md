# Speech capture measurements (2027-01-01)

Compiled the common EnergySpeechDetector, TurnTracker and CaptureRecorder from 9aadc5fcec with K2 JVM 2.4.21, AudioFrames and the dbfs function extracted unchanged from ClipDecoder. Replayed 16 kHz PCM in 256-sample hops, recording from Candidate and forwarding on Confirmed until but excluding Ended as in ExternalGate. Reset on each end. Every start/end list matched gate.py (full, not early offers): 178 clips x three gains x three leads = 1,602/1,602. Local scripts and logs: /opt/baken/research/voice-capture-20270101 (Run.kt, stats.py, base).
