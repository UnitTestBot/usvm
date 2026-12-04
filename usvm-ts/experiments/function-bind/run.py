"""Run a bind prototype against a temporary copy of the public Calls checkout."""

import argparse
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory


HERE = Path(__file__).resolve().parent
BASE = "7e74b8061fd86d69b7bc22d8a5e2b535e6e2c6ad"
TEST = "org.usvm.machine.call.ExperimentalFunctionBindTest"


def main(gradle_arguments):
    repository = Path(subprocess.check_output(
        ["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True,
    ).strip())
    patch = HERE / "experiment.patch"
    with TemporaryDirectory(prefix="usvm-bind-experiment-") as temporary:
        checkout = Path(temporary) / "usvm"
        subprocess.run(["git", "clone", "--shared", "--no-checkout", repository, checkout], check=True)
        subprocess.run(["git", "switch", "--detach", BASE], cwd=checkout, check=True)
        subprocess.run(["git", "apply", "--check", patch], cwd=checkout, check=True)
        subprocess.run(["git", "apply", patch], cwd=checkout, check=True)

        kotlin_tests = checkout / "usvm-ts/src/test/kotlin/org/usvm/machine/call"
        resources = checkout / "usvm-ts/src/test/resources/models/function-bind-experiment"
        resources.mkdir(parents=True)
        shutil.copyfile(HERE / "ExperimentalFunctionBindTest.kt", kotlin_tests / "ExperimentalFunctionBindTest.kt")
        shutil.copyfile(HERE / "BindContract.ts", resources / "BindContract.ts")
        subprocess.run(["./gradlew", ":usvm-ts:test", "--tests", TEST, *gradle_arguments], cwd=checkout, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("gradle_arguments", nargs=argparse.REMAINDER, help="Gradle arguments after --")
    arguments = parser.parse_args().gradle_arguments
    main(arguments[1:] if arguments[:1] == ["--"] else arguments)
