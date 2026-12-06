"""Build the RAK5205-L target from the vendor's Keil project source list."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--toolchain", required=True, type=Path, help="Directory containing arm-none-eabi-gcc")
    parser.add_argument("--output", type=Path, default=Path(__file__).parent / "build")
    parser.add_argument("--baseline", action="store_true", help="Disable the HDC1080 extension")
    args = parser.parse_args()
    source_root = Path(__file__).resolve().parent / "rak5205-custom"
    project = source_root / "demo/Keil/RAK811/RAK811.uvprojx"
    target = next(item for item in ET.parse(project).iter("Target")
                  if item.findtext("TargetName") == "RAK5205_LF")
    compiler = target.find(".//Cads/VariousControls")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    cmsis = source_root / "src/board/RAK811/cmsis/arm-gcc"
    sources = []
    for value in target.findall(".//FilePath"):
        path = (project.parent / value.text.replace("\\", "/")).resolve()
        if path.suffix.lower() == ".s":
            path = cmsis / path.name
        if path.suffix.lower() in {".c", ".s"} and path not in sources:
            sources.append(path)
    if not args.baseline:
        sources.append(source_root / "src/application/RAK811/hdc1080.c")
        sources.append(source_root / "src/application/RAK811/bh1750.c")
        sources.append(source_root / "src/application/RAK811/node_runtime.c")
        sources.append(source_root / "src/application/RAK811/sample_queue.c")
    includes = [str((project.parent / item.replace("\\", "/")).resolve())
                for item in compiler.findtext("IncludePath").split(";") if item]
    cpu = ["-mcpu=cortex-m3", "-mthumb"]
    flags = cpu + ["-Os", "-g", "-fcommon", "-ffunction-sections", "-fdata-sections", "-DSTM32L151xBA"]
    flags += ["-D" + value for value in compiler.findtext("Define").split()]
    if not args.baseline:
        flags.append("-DRAK5205_HDC1080")
    flags += ["-I" + path for path in includes]

    def run(tool, *command):
        subprocess.run([str(args.toolchain.resolve() / ("arm-none-eabi-" + tool)), *map(str, command)],
                       check=True)

    def compile_source(index_source):
        index, source = index_source
        obj = output / f"{index:03d}-{source.stem}.o"
        run("gcc", *flags, "-c", source, "-o", obj)
        return obj

    with ThreadPoolExecutor(max_workers=6) as workers:
        objects = list(workers.map(compile_source, enumerate(sources)))
    name = output / "rak5205-lf"
    elf = name.with_suffix(".elf")
    response = output / "link.rsp"
    response.write_text("\n".join('"' + obj.as_posix() + '"' for obj in objects), encoding="ascii")
    linker = output / "rak5205.ld"
    layout = (cmsis / "stm32l1xx_md_flash.ld").read_text(encoding="ascii")
    flash = "ORIGIN = 0x08000000, LENGTH = 128K"
    if flash not in layout:
        raise ValueError("Unexpected upstream flash layout")
    # The legacy firmware stores its configuration starting at 0x0801E000.
    linker.write_text(layout.replace(flash, "ORIGIN = 0x08000000, LENGTH = 120K"), encoding="ascii")
    run("gcc", *cpu, "--specs=nano.specs", "--specs=nosys.specs",
        "-T", linker, "-Wl,--gc-sections",
        "-Wl,-Map=" + str(name.with_suffix(".map")), "-u", "_printf_float", "-u", "_scanf_float",
        "@" + str(response), "-lm", "-o", elf)
    run("objcopy", "-O", "ihex", elf, name.with_suffix(".hex"))
    run("objcopy", "-O", "binary", elf, name.with_suffix(".bin"))
    run("size", elf)


if __name__ == "__main__":
    main()
