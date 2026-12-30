#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sha256sum -c upstream.sha256
ndk=${NDK:-${ANDROID_HOME:-"$HOME/Android/Sdk"}/ndk/28.2.13676358}
tools=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
out=$(realpath -m "${1:-../build/proot-revision}")
tree=$(mktemp -d)
trap 'rm -rf -- "$tree"' EXIT
for pkg in src talloc shmem json-c; do
  file=$pkg.tgz
  if [ "$pkg" = talloc ]; then file=talloc.tar.gz; fi
  mkdir "$tree/$pkg"
  tar -xzf "source/$file" -C "$tree/$pkg"
done
cp replace.h "$tree/talloc/"
patch -p1 -d "$tree/src" < android.patch
patch -p1 -d "$tree/src" < exit-kill.patch
cp -r "$tree/src" "$tree/src-agy"
patch -p1 -d "$tree/src-agy" < agy-revision.patch
cp agy-revision.c "$tree/src-agy/src/extension/"
export LC_ALL=C
export OBJDUMP="$tools/llvm-objdump" OBJCOPY="$tools/llvm-objcopy"
flags=(-fPIC -O2 "-ffile-prefix-map=$tree=." "-fdebug-prefix-map=$tree=.")

# launcher <abi> <source tree> <Android API> <version> <output name>
launcher() {
  local prefix=$tree/$1
  local target=x86_64
  if [ "$1" = arm64-v8a ]; then target=aarch64; fi
  export CC="$tools/$target-linux-android$3-clang"
  "$CC" "${flags[@]}" -D_GNU_SOURCE -I"$tree/talloc" -c "$tree/talloc/talloc.c" -o "$prefix/talloc.o"
  "$CC" "${flags[@]}" -std=c11 -include fcntl.h -D_PATH_TMP='"/tmp/"' -c "$tree/shmem/shmem.c" -o "$prefix/shmem.o"
  rm -rf "$prefix/lib/libtalloc.a" "$prefix/lib/libandroid-shmem.a" "$prefix/proot"
  "$tools/llvm-ar" rcs "$prefix/lib/libtalloc.a" "$prefix/talloc.o"
  "$tools/llvm-ar" rcs "$prefix/lib/libandroid-shmem.a" "$prefix/shmem.o"
  cp -r "$2/src" "$prefix/proot"
  (
    cd "$prefix/proot"
    export CFLAGS="${flags[*]} -DARG_MAX=131072 -DVERSION=\\\"$4\\\" -fno-strict-aliasing"
    export CPPFLAGS="-I$prefix/include"
    export LDFLAGS="-L$prefix/lib -Wl,-z,max-page-size=16384 -Wl,--gc-sections"
    make -j3 GIT=false CC="$CC" PROOT_WITH_LIBANDROID_SHMEM=true PROOT_UNBUNDLE_LOADER=/system/lib64
    "$tools/llvm-strip" --strip-unneeded -o "$out/$1/$5_exec.so" proot
    "$tools/llvm-strip" --strip-unneeded -o "$out/$1/$5_loader.so" loader/loader
    chmod 755 "$out/$1/$5"_*.so
  )
}

for abi in x86_64 arm64-v8a; do
  prefix=$tree/$abi
  mkdir -p "$prefix/include/sys" "$prefix/lib" "$out/$abi"
  cmake -S "$tree/json-c" -B "$prefix/json" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-28 \
    -DCMAKE_INSTALL_PREFIX="$prefix" -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_TESTING=OFF -DBUILD_APPS=OFF \
    -DCMAKE_DISABLE_FIND_PACKAGE_Doxygen=ON -DBUILD_SHARED_LIBS=OFF -DBUILD_STATIC_LIBS=ON \
    -DDISABLE_WERROR=ON -DDISABLE_BSYMBOLIC=ON -DCMAKE_C_FLAGS="-ffile-prefix-map=$tree=."
  cmake --build "$prefix/json" --parallel 3 --target install
  cp "$tree/talloc/talloc.h" "$prefix/include/"
  cp "$tree/shmem/shm.h" "$prefix/include/sys/"
  # API 24 keeps the default launcher free of libandroid.so, which every command would have to load.
  launcher "$abi" "$tree/src" 24 5.1.107.105-rikki libproot
  launcher "$abi" "$tree/src-agy" 28 5.1.107.105-rikki-revision libproot_agy
done
