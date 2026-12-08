import sys
from importlib.metadata import distribution
from pathlib import Path

spec_dir = Path(SPECPATH)
repo = spec_dir.parent.parent

licenses = [(str(Path(sys.base_prefix) / 'LICENSE.txt'), 'licenses/Python')]
requirements = (spec_dir / 'requirements-build.txt').read_text(encoding='utf-8')
runtime_names = [
    line.split('==', 1)[0].split('[', 1)[0]
    for line in requirements.split('# Build tools', 1)[0].splitlines()
    if '==' in line
]
for name in [*runtime_names, 'pyinstaller']:
    package = distribution(name)
    for entry in package.files or ():
        if '.dist-info/' not in entry.as_posix():
            continue
        if any(part.upper().startswith(('LICENSE', 'NOTICE', 'COPYING')) for part in entry.parts):
            licenses.append((str(package.locate_file(entry)), f'licenses/{name}'))

analysis = Analysis(
    [str(repo / 'cursorly' / 'main.py')],
    pathex=[str(repo)],
    datas=licenses,
    hiddenimports=[
        'anyio._backends._asyncio',
        'uvicorn.lifespan.on',
        'uvicorn.loops.auto',
        'uvicorn.protocols.http.auto',
        'uvicorn.protocols.websockets.auto',
    ],
)
archive = PYZ(analysis.pure)
app = EXE(
    archive,
    analysis.scripts,
    exclude_binaries=True,
    name='Cursorly',
    console=True,
    icon=str(spec_dir / 'Cursorly.ico'),
    upx=False,
)
bundle = COLLECT(app, analysis.binaries, analysis.datas, name='Cursorly', upx=False)
