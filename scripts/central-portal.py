#!/usr/bin/env python3
"""原生 Central Portal bundle 上传与状态查询，不自动重试上传。"""
import argparse
import base64
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
API = 'https://central.sonatype.com/api/v1/publisher'
PUBLIC = 'https://repo.maven.apache.org/maven2/'


def properties(path):
    result = {}
    if path.is_file():
        for line in path.read_text().splitlines():
            if '=' in line and not line.lstrip().startswith(('#', '!')):
                key, value = line.split('=', 1)
                result[key.strip()] = value.strip()
    return result


def credentials():
    # 和 Gradle 发布脚本使用相同的完整配对优先级，不混用来源。
    sources = [properties(ROOT / '.gradle/gradle.properties'),
               properties(Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'gradle.properties')]
    for source in sources:
        for username, password in [('mavenCentralUsername', 'mavenCentralPassword'),
                                   ('centralUsername', 'centralPassword')]:
            if source.get(username) and source.get(password):
                return source[username], source[password]
    for username, password in [('CENTRAL_TOKEN_USERNAME', 'CENTRAL_TOKEN_PASSWORD'),
                               ('MAVEN_CENTRAL_USERNAME', 'MAVEN_CENTRAL_PASSWORD')]:
        if os.environ.get(username) and os.environ.get(password):
            return os.environ[username], os.environ[password]
    raise RuntimeError('未配置同一来源的完整 Central Token 配对')


def checked_bundle(path):
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    coordinates = []
    with zipfile.ZipFile(path) as archive:
        names = {n for n in archive.namelist() if not n.endswith('/')}
        for name in names:
            if name.startswith('/') or '..' in Path(name).parts:
                raise RuntimeError('bundle 包含非法路径')
        for name in sorted(n for n in names if n.endswith('.pom')):
            pom = ET.fromstring(archive.read(name))
            group, artifact, version = [pom.findtext('m:' + key, namespaces=ns)
                                        for key in ['groupId', 'artifactId', 'version']]
            if not group or not artifact or not version or version.endswith('SNAPSHOT'):
                raise RuntimeError('原生正式发布要求完整且非 SNAPSHOT 的坐标')
            directory = f"{group.replace('.', '/')}/{artifact}/{version}/"
            prefix = directory + artifact + '-' + version
            if name != prefix + '.pom':
                raise RuntimeError('POM 坐标与 bundle 路径不匹配')
            packaging = pom.findtext('m:packaging', default='jar', namespaces=ns)
            for suffix in ['.' + packaging, '-sources.jar', '-javadoc.jar', '.pom']:
                if prefix + suffix not in names:
                    raise RuntimeError('缺少必需发布产物：' + prefix + suffix)
            coordinates.append((group, artifact, version, name))
        if not coordinates:
            raise RuntimeError('bundle 内未找到 POM')
        # 上传前核对每个正文的签名旁文件与必需校验和，避免打包遗漏。
        bodies = [n for n in names if n.endswith(('.jar', '.aar', '.pom', '.module'))]
        for name in bodies:
            if name + '.asc' not in names:
                raise RuntimeError('缺少签名：' + name)
            for target in [name, name + '.asc']:
                data = archive.read(target)
                for algorithm in ['md5', 'sha1']:
                    expected = hashlib.new(algorithm, data).hexdigest()
                    if archive.read(target + '.' + algorithm).decode().strip().lower() != expected:
                        raise RuntimeError('校验和错误：' + target)
    return coordinates


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    operation = parser.add_mutually_exclusive_group(required=True)
    operation.add_argument('--bundle', type=Path, help='提交正式自动发布的 ZIP')
    operation.add_argument('--status', help='只查询指定 deployment ID')
    parser.add_argument('--check-only', action='store_true', help='仅本地核对 bundle，不上传')
    args = parser.parse_args()
    coordinates = checked_bundle(args.bundle) if args.bundle else []
    if args.check_only:
        if not args.bundle:
            raise RuntimeError('--check-only 必须与 --bundle 一起使用')
        print(f'bundle 检查通过：{len(coordinates)} 个坐标')
        return
    pair = credentials()
    auth = 'Bearer ' + base64.b64encode(':'.join(pair).encode()).decode()

    def safe(text):
        for secret in [*pair, auth, auth.removeprefix('Bearer ')]:
            text = text.replace(secret, '[已脱敏]')
        return text

    def request(url, data=b'', content_type=None):
        headers = {'Authorization': auth}
        if content_type:
            headers['Content-Type'] = content_type
        req = urllib.request.Request(url, data=data, headers=headers, method='POST')
        try:
            with urllib.request.urlopen(req, timeout=90) as response:
                return response.read().decode().strip()
        except urllib.error.HTTPError as error:
            raise RuntimeError(safe(f'HTTP {error.code}：{error.read().decode()}')) from None
        except (OSError, TimeoutError):
            raise RuntimeError('请求中断；上传可能已受理，请先查 Portal，不要直接重传') from None

    if args.status:
        response = json.loads(request(API + '/status?' + urllib.parse.urlencode({'id': args.status})))
        print(safe(json.dumps(response, ensure_ascii=False)))
        return
    # 网络错误与限流不等同于版本不存在；仅明确 404 才继续。
    for group, artifact, version, pom in coordinates:
        try:
            with urllib.request.urlopen(PUBLIC + pom, timeout=30):
                raise RuntimeError(f'目标版本已存在，禁止覆盖：{group}:{artifact}:{version}')
        except urllib.error.HTTPError as error:
            if error.code != 404:
                raise RuntimeError(f'公开版本检查失败：HTTP {error.code}') from None
    report_file = ROOT / 'build/central-portal/latest-deployment.json'
    payload = args.bundle.read_bytes()
    bundle_hash = hashlib.sha256(payload).hexdigest()
    if report_file.is_file():
        previous = json.loads(report_file.read_text())
        if previous.get('bundleSha256') == bundle_hash:
            raise RuntimeError('此 bundle 已尝试上传，请先查询已有 deployment 记录，禁止直接重传')
    name = 'KOOM-' + time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())
    report = {'name': name, 'bundleSha256': bundle_hash, 'startedAt': time.time(), 'state': 'UPLOADING'}
    report_file.parent.mkdir(parents=True, exist_ok=True)
    # 先记录非敏感尝试信息，响应超时也不会丢失本次上传标识。
    report_file.write_text(json.dumps(report, ensure_ascii=False, indent=2))
    boundary = 'central_' + uuid.uuid4().hex
    data = (f'--{boundary}\r\nContent-Disposition: form-data; name="bundle"; filename="{args.bundle.name}"\r\n'
            'Content-Type: application/octet-stream\r\n\r\n').encode() + payload + f'\r\n--{boundary}--\r\n'.encode()
    deployment = request(API + '/upload?' + urllib.parse.urlencode({'name': name, 'publishingType': 'AUTOMATIC'}),
                         data, 'multipart/form-data; boundary=' + boundary)
    uuid.UUID(deployment)
    report.update({'deploymentId': deployment, 'state': 'ACCEPTED', 'acceptedAt': time.time()})
    report_file.write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print('Portal 已受理，尚需等待发布并核验公开下载：' + deployment)


if __name__ == '__main__':
    try:
        main()
    except (RuntimeError, OSError, ValueError, KeyError, zipfile.BadZipFile) as error:
        print('操作未完成：' + str(error), file=sys.stderr)
        sys.exit(1)
