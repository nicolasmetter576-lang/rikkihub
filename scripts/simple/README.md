# SQLite simple 搜索扩展

应用直接打包 `app/src/main/jniLibs/{arm64-v8a,x86_64}/libsimple.so`。常规 Gradle 构建无需执行这里的脚本。只有重建这两个文件才需要下列步骤。

## 准备两个源包

从仓库根目录执行。已有同名文件时可跳过下载。重建脚本会校验完整源包的 SHA-256，并比对 [项目主词典](../../app/src/main/assets/simple_dict/jieba.dict.utf8)与固定版本 cppjieba 中主词典的 SHA-256。

```sh
mkdir -p /tmp/simple-sources
curl -fL https://codeload.github.com/wangfenjin/simple/tar.gz/refs/tags/v0.6.1 \
    -o /tmp/simple-sources/simple.tar.gz
curl -fL https://codeload.github.com/yanyiwu/cppjieba/tar.gz/194c144d8b5ed1baf3190d07c5226e804454ab47 \
    -o /tmp/simple-sources/cppjieba.tar.gz
```

上游改动归档或词典时，请先核对 [compact.patch](compact.patch) 的适用性和所有旧索引的查询结果，再调整 [rebuild.py](rebuild.py) 中的校验值。

## 离线重建

本次使用 Linux x86_64、Python 3.12.3、zlib 1.3、GNU patch、Make、CMake 3.28.3、g++ 13.3.0 和 Android NDK 29.0.14206865。重建两个 Android 库时也需要本机 C++14 编译器来导出上游拼音数据。复现二进制摘要请保持工具链版本一致。Android 目标为 API 26，链接使用 16 KiB 页面对齐。

```sh
python3 scripts/simple/rebuild.py /tmp/simple-sources /tmp/simple-android \
    --ndk "$HOME/Android/Sdk/ndk/29.0.14206865"
for abi in arm64-v8a x86_64; do
    cmp "/tmp/simple-android/$abi/libsimple.so" "app/src/main/jniLibs/$abi/libsimple.so"
done
```

省略 `--ndk` 可借助本机 C++14 编译器及 zlib 开发头文件构建 Linux 对照库，输出到指定目录的 `reference/libsimple.so` 和 `compact/libsimple.so`。前者使用原版分词器，后者使用紧凑词典。请在各自独立进程中加载动态库，调用 `jieba_dict` 后比较相同输入的 `jieba_query`、FTS5 排名、片段、位置以及跨版本索引读取结果。

## 数据边界

主词典按 Unicode 码点顺序逐层存储子节点，用相同的词频、长度和词性共用终结项。生成器只接受固定主词典，使用 16 位无符号数表示它的字符、子节点数量及终结项编号。运行时用系统 zlib 解压一次，在目标设备上用整数频率计算双精度对数权重。

`export_pinyin.cpp` 在应用补丁前调用原版 `PinYin::get_pinyin`，按原始字节和顺序导出各码点的共位 token。脚本将完全相同的读音序列去重，每 256 个码点一页。目标库直接读取常量数组，未命中的字符返回空序列。组合声调标记的旧输出中有不构成完整 UTF-8 的字节，不能在导出过程中解码或规范化。查询时的拼音拆分沿用原实现。更新词表后应同时核对 FTS5 token 的顺序、标志、原始字节及偏移量。

`jieba_dict` 指定的目录仍提供 `hmm_model.utf8` 和 `user.dict.utf8`。用户词保留上游的全码点 Trie，允许覆盖主词条和使用扩展平面字符。查询继续经过原有 MixSegment、动态规划、HMM 及拼音规则。这个裁剪版面向应用的 SQLite 接口，不提供通用 cppjieba C++ API，也不从目录替换内置主词典。上游许可见 [LICENSES.txt](LICENSES.txt)，同一份声明嵌入动态库。
