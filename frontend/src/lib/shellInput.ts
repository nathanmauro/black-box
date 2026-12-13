const shellTools = new Set([
  "bash",
  "shell",
  "exec_command",
  "run_command",
  "shell_command",
  "run_terminal_command",
]);
const commandKeys = ["command", "cmd", "script", "CommandLine"];
const cwdKeys = ["cwd", "workdir", "Cwd"];

export function shellToolName(value: string | null | undefined) {
  const name = value
    ?.trim()
    .toLowerCase()
    .replace(/^functions\./, "");

  return name && shellTools.has(name) ? name : null;
}

function firstField(input: Record<string, unknown>, keys: string[]) {
  return (
    keys
      .map((key) => input[key])
      .find((value): value is string => typeof value === "string" && Boolean(value.trim())) ?? null
  );
}

export function shellCommand(input: Record<string, unknown> | null) {
  return input ? firstField(input, commandKeys) : null;
}

export function shellWorkingDirectory(input: Record<string, unknown>) {
  return firstField(input, cwdKeys);
}

export function hasExtraShellInput(
  input: Record<string, unknown>,
  command: string,
  cwd: string | null,
) {
  return Object.entries(input).some(
    ([key, value]) =>
      !(commandKeys.includes(key) && value === command) &&
      !(cwdKeys.includes(key) && value === cwd),
  );
}
