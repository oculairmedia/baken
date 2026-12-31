package ca.oculair.baken.runtime.local

import ca.oculair.baken.data.runtime.OnDeviceServedModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** LM Studio's native model list, which letta-code's `lmstudio` provider asks for first. */
internal const val LM_STUDIO_MODELS_PATH = "/api/v0/models"

/**
 * letta-mobile-by4vm.121: the bridge's model in LM Studio's `/api/v0/models` shape.
 *
 * letta-code 0.34.14 (`lmStudioDiscover` → `parseLmStudioModels`) marks a model image-capable only
 * from this list (`type: "vlm"` or `capabilities` containing `vision`); otherwise it replaces every
 * image with "(image omitted: model does not support images)" before calling the bridge. The
 * capability comes from the model catalog ([OnDeviceModelCapability.supportsImages]).
 *
 * Advertise the padded window: without it letta-code defaults to 128000 on model.update.
 */
internal fun lmStudioModelsBody(servedModelId: String, capability: OnDeviceModelCapability, contextTokens: Int): JsonObject =
    buildJsonObject {
        put("object", "list")
        put(
            "data",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("id", servedModelId)
                        put("object", "model")
                        put("type", if (capability.supportsImages == true) "vlm" else "llm")
                        put("publisher", "letta-mobile")
                        put("state", "loaded")
                        put("loaded_context_length", OnDeviceServedModel(servedModelId, contextTokens).lettaCodeWindow)
                        put(
                            "capabilities",
                            buildJsonArray { if (capability.supportsImages == true) add(JsonPrimitive("vision")) },
                        )
                    },
                )
            },
        )
    }
