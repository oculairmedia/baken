#!/usr/bin/env bash
# Run from android-compose. Keep the existing independent fixtures and virtual clocks.
set -eu
exec timeout 600 gradle-slot ./gradlew :sharedLogic:jvmTest \
  --tests '*AppServerTurnEngineTurnBoundaryTest' \
  --tests '*AppServerTurnEngineApprovalTest' \
  --tests '*AppServerTurnEngineAbortTest' \
  --tests '*AppServerTurnEngineReconnectGraceTest' \
  --tests '*AppServerTurnEngineBusyReleaseTest' \
  --tests '*TurnReducerTest' --tests '*TurnCompletionTest' \
  --tests '*IrohDropTokenReconcileReproTest'
