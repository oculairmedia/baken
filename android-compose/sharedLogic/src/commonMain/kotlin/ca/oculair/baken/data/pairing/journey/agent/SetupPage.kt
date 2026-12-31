package ca.oculair.baken.data.pairing.journey.agent

/** Steps in the first-agent setup flow. */
enum class SetupPage { SOURCE, PROVIDERS, MODELS, NAME, CREATING, FINISHED }
/** Recoverable failures presented without host credentials. */
enum class SetupFailure { PROVIDERS, CONNECT, MODELS, CREATE, OPEN }
