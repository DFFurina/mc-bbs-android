#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""mc-bbs-android 静态资源引用自检。

不依赖网络、不依赖 Android SDK，只用标准库。CI 在 assembleRelease 之前跑，
缺失引用会直接以退出码 1 阻断发布。

检查项：
  1. Java 里 `R.<type>.<name>` 引用的资源，在该模块的 res/ 里是否定义。
  2. xml 里 `@string/` `@drawable/` `@color/` `@style/` `@mipmap/` `@layout/` `@id/`
     引用，在本模块或 core 模块里是否存在（资源合并规则）。
  3. app 模块 AndroidManifest.xml 里 activity 的 android:name 对应 Java 文件是否存在。
  4. 模块下不应出现 *.kt（本项目纯 Java）。

用法：
  python scripts/check_refs.py            # 模块目录不存在时打印 SKIP 并跳过
  python scripts/check_refs.py --strict   # 模块缺失视为错误
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_MODULES = ["core", "app_minebbs", "app_klpbbs"]

# R 字段名 -> 资源目录/标签
VALUE_TAGS = {
    "string": "string",
    "drawable": "drawable",
    "color": "color",
    "style": "style",
    "dimen": "dimen",
    "integer": "integer",
    "bool": "bool",
    "array": "array",
    "string-array": "string-array",
    "integer-array": "integer-array",
    "attr": "attr",
}
FILE_DIRS = ("drawable", "layout", "mipmap", "anim", "animator", "menu", "raw", "xml", "font", "color", "id")
XML_NS = ("string", "drawable", "color", "style", "mipmap", "layout", "id", "dimen", "anim", "menu", "raw")

# R 字段类型 -> 取值目录：values 里按 <tag name>，files 里按 res 子目录文件名
R_TYPE_BUCKET = {
    "string": "values", "color": "values", "style": "values", "dimen": "values",
    "integer": "values", "bool": "values", "array": "values", "attr": "values",
    "string-array": "values", "integer-array": "values",
    "drawable": "files", "mipmap": "files", "layout": "files", "anim": "files",
    "animator": "files", "menu": "files", "raw": "files", "font": "files",
    "xml": "files", "id": "ids",
}
errors = []
oks = []
skipped = []


def report_err(path, line, msg):
    errors.append("ERROR %s:%s %s" % (path, line, msg))


def normalize(name):
    """资源文件名里的 - 和 . 在 R 里是 _，两种写法都收。"""
    out = {name}
    out.add(name.replace("-", "_").replace(".", "_"))
    return out


def in_pool(name, pool):
    """R 引用（下划线）与文件名（可能带 - 或 .）比对。"""
    return name in pool or name in normalized_pool(pool)


def normalized_pool(pool):
    out = set()
    for p in pool:
        out.update(normalize(p))
    return out


def read_text(path):
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        return fh.read()


def rel(path):
    try:
        return os.path.relpath(path, ROOT).replace(os.sep, "/")
    except ValueError:
        return path


def module_list():
    settings = os.path.join(ROOT, "settings.gradle")
    mods = []
    if os.path.isfile(settings):
        for m in re.finditer(r"^\s*include\s+['\"]:([A-Za-z0-9_\-]+)['\"]", read_text(settings), re.M):
            mods.append(m.group(1))
    for m in DEFAULT_MODULES:
        if m not in mods:
            mods.append(m)
    return mods


def res_root(mod):
    """Android 资源根目录：<mod>/src/main/res。"""
    return os.path.join(ROOT, mod, "src", "main", "res")


def manifest_path(mod):
    return os.path.join(ROOT, mod, "src", "main", "AndroidManifest.xml")


def res_dirs(mod):
    base = res_root(mod)
    if not os.path.isdir(base):
        return []
    return [os.path.join(base, d) for d in sorted(os.listdir(base)) if os.path.isdir(os.path.join(base, d))]


def collect_resources(mod):
    """返回 (values, files)：values 是 {type: set(name)}，files 是 {dir_type: set(name)}。"""
    values = {t: set() for t in VALUE_TAGS}
    files = {d: set() for d in FILE_DIRS}
    for d in res_dirs(mod):
        dname = os.path.basename(d)
        if dname.startswith("values"):
            for xml in sorted(os.listdir(d)):
                if not xml.endswith(".xml"):
                    continue
                text = read_text(os.path.join(d, xml))
                for tag in VALUE_TAGS:
                    for m in re.finditer(r"<%s\b[^>]*?\bname\s*=\s*\"([^\"]+)\"" % re.escape(tag), text):
                        values[tag].add(m.group(1))
        else:
            key = re.match(r"([a-z]+)", dname)
            key = key.group(1) if key else dname
            if key not in files:
                continue
            for name in sorted(os.listdir(d)):
                full = os.path.join(d, name)
                if not os.path.isfile(full):
                    continue
                stem = name.rsplit(".", 1)[0] if "." in name else name
                # 只认 9-patch/普通图片与 xml 资源，忽略 .swp 之类的残留
                if not re.search(r"\.(png|jpg|jpeg|webp|gif|xml|9\.png)$", name):
                    continue
                stem = re.sub(r"\.9$", "", stem)
                files[key].update(normalize(stem))
    return values, files


def collect_layout_ids(mod):
    """布局与 ids.xml 里的 @+id 定义。"""
    ids = set()
    for d in res_dirs(mod):
        for name in sorted(os.listdir(d)):
            if not name.endswith(".xml"):
                continue
            text = read_text(os.path.join(d, name))
            for m in re.finditer(r"@\+id/([A-Za-z0-9_.]+)", text):
                ids.add(m.group(1))
    return ids


def java_files(mod):
    out = []
    base = os.path.join(ROOT, mod)
    for cur, dirs, fs in os.walk(base):
        dirs[:] = [x for x in dirs if x not in ("build", ".gradle")]
        for f in fs:
            if f.endswith(".java"):
                out.append(os.path.join(cur, f))
    return sorted(out)


def check_java_refs(mod, res, core_res):
    values, files = res
    cov_values, cov_files = core_res if core_res else ({}, {})
    ids = collect_layout_ids(mod)
    total = 0
    for path in java_files(mod):
        text = read_text(path)
        for i, line in enumerate(text.splitlines(), 1):
            for m in re.finditer(r"(?<![A-Za-z0-9_.$])R\.([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)", line):
                rtype, rname = m.group(1), m.group(2)
                total += 1
                bucket = R_TYPE_BUCKET.get(rtype)
                if bucket is None:
                    # 未知资源类型（如 android.R.layout），只记录不报错
                    continue
                if bucket == "ids":
                    if rname in ids:
                        continue
                    report_err(rel(path), i, "R.id.%s 未在任何布局的 @+id 或 ids.xml 中定义" % rname)
                    continue
                pool = values.get(rtype, set()) if bucket == "values" else files.get(rtype, set())
                if in_pool(rname, pool):
                    continue
                # app 模块可以引用 core 的资源（资源合并）
                if mod != "core" and core_res is not None:
                    cpool = cov_values.get(rtype, set()) if bucket == "values" else cov_files.get(rtype, set())
                    if in_pool(rname, cpool):
                        continue
                report_err(rel(path), i, "R.%s.%s 在 %s/src/main/res 里找不到定义" % (rtype, rname, mod))
    return total


def xml_pool(rtype, values, files, ids=None):
    """按类型取资源池：values 里的 <tag name>、文件形式、或 @+id 定义。
    注意必须先按 R_TYPE_BUCKET 判定取值目录，不能按“键是否存在”判定：
    values 字典里每个 tag 都存在（可能是空集），drawable/mipmap 实际是文件形式。"""
    if rtype == "id":
        return ids if ids is not None else set()
    bucket = R_TYPE_BUCKET.get(rtype)
    if bucket == "values":
        return values.get(rtype, set())
    if bucket == "files":
        return files.get(rtype, set())
    # 未登记的类型：两处都看
    return set(values.get(rtype, set())) | set(files.get(rtype, set()))


def check_xml_refs(mod, res, core_res, core_ids):
    own_values, own_files = res
    cov_values, cov_files = core_res if core_res else ({}, {})
    own_ids = collect_layout_ids(mod)
    total = 0
    targets = []
    manifest = manifest_path(mod)
    if os.path.isfile(manifest):
        targets.append(manifest)
    for d in res_dirs(mod):
        for name in sorted(os.listdir(d)):
            if name.endswith(".xml"):
                targets.append(os.path.join(d, name))
    for path in targets:
        text = read_text(path)
        for i, line in enumerate(text.splitlines(), 1):
            for m in re.finditer(r'"@(?!android:|\+)([a-z]+)/([A-Za-z0-9_.]+)"', line):
                rtype, rname = m.group(1), m.group(2)
                if rtype not in XML_NS or rtype == "android":
                    continue
                total += 1
                ok = in_pool(rname, xml_pool(rtype, own_values, own_files, own_ids))
                scope = "%s/src/main/res" % mod
                if not ok and mod != "core" and core_res is not None:
                    ok = in_pool(rname, xml_pool(rtype, cov_values, cov_files, core_ids))
                    scope += " 与 core/src/main/res"
                if not ok:
                    report_err(rel(path), i, "@%s/%s 在 %s 里找不到" % (rtype, rname, scope))
    return total


def check_manifest_activity(mod):
    manifest = manifest_path(mod)
    if not os.path.isfile(manifest):
        return 0
    text = read_text(manifest)
    total = 0
    # 两种写法都要认，且单个标签的匹配不能越过下一个 '<'：
    #   自闭合 <activity ... />   普通 <activity ...>
    # 属性可以换行书写，所以用 re.S。
    tag_re = re.compile(r"<activity\b(?:[^<>]*?/>|[^<>]*?>)")
    for tm in tag_re.finditer(text):
        tag = tm.group(0)
        nm = re.search(r'android:name\s*=\s*"([^"]+)"', tag, re.S)
        if not nm:
            continue
        name = nm.group(1)
        line = text.count("\n", 0, tm.start()) + 1
        total += 1
        if "<" in name or ">" in name:
            continue  # 模板/占位类名，跳过
        if name.startswith("android.") or name.startswith("com.android."):
            continue
        if name.startswith("."):
            pkg = re.search(r'package\s*=\s*"([^"]+)"', text)
            if not pkg:
                # AGP 8 允许 manifest 不写 package，从 namespace（build.gradle）取
                gradle = os.path.join(ROOT, mod, "build.gradle")
                pkg = re.search(r'namespace\s+[\'"]?([A-Za-z0-9_.]+)', read_text(gradle)) if os.path.isfile(gradle) else None
            if not pkg:
                report_err(rel(manifest), line, "%s 用了相对类名但找不到 package/namespace" % name)
                continue
            fq = pkg.group(1) + name
        else:
            fq = name
        cls = fq.replace(".", os.sep) + ".java"
        # 类文件在 <mod>/src/main/java/<包名路径>.java，也可以在 core 里实现
        cand = [os.path.join(ROOT, mod, "src", "main", "java", cls),
                os.path.join(ROOT, "core", "src", "main", "java", cls)]
        if not any(os.path.isfile(c) for c in cand):
            report_err(rel(manifest), line, "activity %s 对应的 Java 文件不存在（src/main/java/%s）"
                       % (name, cls.replace(os.sep, "/")))
    return total


def check_kotlin(mod):
    bad = []
    for cur, dirs, fs in os.walk(os.path.join(ROOT, mod)):
        dirs[:] = [x for x in dirs if x not in ("build", ".gradle")]
        for f in fs:
            if f.endswith(".kt"):
                bad.append(rel(os.path.join(cur, f)))
    for b in bad:
        errors.append("ERROR %s 本项目禁用 Kotlin，发现 .kt 文件" % b)
    return len(bad)


def main():
    strict = "--strict" in sys.argv[1:]
    mods = module_list()
    print("== check_refs.py 根目录: %s" % ROOT)
    print("== 资源根目录约定: <mod>/src/main/res，清单: <mod>/src/main/AndroidManifest.xml")

    core_res = None
    core_ids = set()
    if os.path.isdir(res_root("core")):
        core_res = collect_resources("core")
        core_ids = collect_layout_ids("core")

    for mod in mods:
        mdir = os.path.join(ROOT, mod)
        if not os.path.isdir(mdir):
            skipped.append(mod)
            print("SKIP %s 模块目录不存在（尚未创建），跳过检查" % mod)
            if strict:
                errors.append("ERROR %s 模块目录缺失（--strict）" % mod)
            continue
        if not os.path.isdir(res_root(mod)):
            # 模块目录在但没有资源根目录：资源池会全空，继续跑只会产生假阳性
            skipped.append(mod)
            print("SKIP %s 无 %s/src/main/res，跳过资源检查" % (mod, mod))
            continue
        res = collect_resources(mod)
        n_java = check_java_refs(mod, res, core_res)
        n_xml = check_xml_refs(mod, res, core_res, core_ids)
        n_act = check_manifest_activity(mod)
        n_kt = check_kotlin(mod)
        oks.append((mod, n_java, n_xml, n_act, n_kt))
        print("OK %s 检查完成 Java引用=%d xml引用=%d activity=%d kt=%d" % (mod, n_java, n_xml, n_act, n_kt))

    for line in errors:
        print(line)

    n_err = len(errors)
    print("---------------------------------------------")
    print("模块数=%d 已检查=%d 跳过=%d 错误=%d" % (len(mods), len(oks), len(skipped), n_err))
    if skipped:
        print("跳过: %s" % ", ".join(skipped))
    # 所有模块都缺失时不算错，避免占位期 CI 误报
    code = 1 if n_err else 0
    print("退出码=%d" % code)
    return code


if __name__ == "__main__":
    sys.exit(main())
