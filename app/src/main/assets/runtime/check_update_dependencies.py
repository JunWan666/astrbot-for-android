"""Check an upstream requirements file without mutating the running Python environment."""
import importlib.metadata
import sys
import tomllib
from pathlib import Path

from packaging.requirements import Requirement
from packaging.specifiers import SpecifierSet


def check(path, project_path):
    failures = []
    project_file = Path(project_path)
    if project_file.is_file():
        project = tomllib.loads(project_file.read_text(encoding="utf-8")).get("project", {})
        python = ".".join(map(str, sys.version_info[:3]))
        supported = SpecifierSet(project.get("requires-python", ""))
        if python not in supported:
            failures.append(f"Python: installed {python}, requires {supported}")
    for raw in Path(path).read_text(encoding="utf-8-sig").splitlines():
        line = raw.split(" #", 1)[0].strip()
        if not line or line.startswith("#"):
            continue
        requirement = Requirement(line)
        if requirement.marker and not requirement.marker.evaluate():
            continue
        if requirement.url:
            failures.append(f"{requirement.name}: direct URL requirement needs runtime maintenance")
            continue
        try:
            version = importlib.metadata.version(requirement.name)
        except importlib.metadata.PackageNotFoundError:
            failures.append(f"{requirement.name}: missing")
        else:
            if not requirement.specifier.contains(version, prereleases=True):
                failures.append(f"{requirement.name}: installed {version}, requires {requirement.specifier}")
    if failures:
        print("\n".join(failures))
        return 1
    print("dependencies-ok")
    return 0


if __name__ == "__main__":
    sys.exit(check(sys.argv[1], sys.argv[2]))
