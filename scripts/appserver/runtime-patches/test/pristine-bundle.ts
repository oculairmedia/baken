/** What a run of the patch loader over a bundle reports. */
interface Outcome {
  skippedPatches: number;
}

/**
 * [apply] with its first complete result remembered, so a file patches the untouched bundle only once. Drifted and
 * duplicated bundles always go through the loader.
 */
export function rememberPristine<Result extends Outcome>(apply: (raw: string) => Result): (raw: string) => Result {
  let pristine: { raw: string; result: Result } | undefined;
  return (raw) => {
    if (pristine?.raw === raw) return pristine.result;
    const result = apply(raw);
    if (!pristine && result.skippedPatches === 0) pristine = { raw, result };
    return result;
  };
}
