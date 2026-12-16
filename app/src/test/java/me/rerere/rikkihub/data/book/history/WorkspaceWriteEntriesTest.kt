package me.rerere.rikkihub.data.book.history

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * 版本史靠每个写入口自己调 WorkspaceChanges.notify。工作区代码里每多一处直接改名、删除、写流，
 * 这里就会失败：先确认它会不会覆盖、删除或移走作品里已有的文件（会就挂上通知），再改下面的数。
 */
class WorkspaceWriteEntriesTest {
    private val rawWrite = Regex(
        """renameTo\(|Files\.move\(|deleteRecursively\(\)|\.delete\(\)|Files\.delete(?:IfExists)?\(|outputStream\(\)|newOutputStream\(|\.writeBytes\(|\.copyTo\(|copyRecursively\(""",
    )

    private val reviewed = mapOf(
        "app/src/main/java/me/rerere/rikkihub/data/book/BookReplacer.kt" to 6, // 撤销记录（.txt.gz 流式压缩与截断标记），在 noBackupFilesDir
        "app/src/main/java/me/rerere/rikkihub/data/book/BookStore.kt" to 3, // 导出的临时文件、索引缓存
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookBranchActions.kt" to 2, // 平行稿建档失败回滚：核对 SHA 一致后清理刚新建的草稿与空目录
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookBranchTable.kt" to 2, // history/branches.json 与备份
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookHistory.kt" to 1, // 回收站恢复失败回滚：删除刚拷出的未提交目标文件（保留回收站槽位）
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookHistoryStore.kt" to 24, // 历史与回收站、原子修复损坏历史对象、手写索引脏标记；清理未完成的平行稿文件和空目录
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookLockTable.kt" to 2, // history/locks.json 与备份
        "app/src/main/java/me/rerere/rikkihub/data/book/history/BookTurnTable.kt" to 5, // history/turns/ 审阅记录
        "app/src/main/java/me/rerere/rikkihub/data/book/transfer/BookImportSource.kt" to 2, // 导入的临时文件
        "app/src/main/java/me/rerere/rikkihub/data/book/transfer/BookImporter.kt" to 5, // 流式写 staging 临时目录；只新建，同名报错
        "app/src/main/java/me/rerere/rikkihub/data/files/FileManagerService.kt" to 4, // 导出 zip 到外部
        "lansync/src/main/java/me/rerere/lansync/FolderIndex.kt" to 1, // 同步索引 index.bin 原子替换，在应用私有目录
        "lansync/src/main/java/me/rerere/lansync/Puller.kt" to 6, // FolderIo：覆盖、挪走、删除已有项前先报 observe（:workspace 在此转 WorkspaceChanges.notify，定稿锁拒写）；其余是下载临时文件与冲突副本（只新建）
        "workspace/src/main/java/me/rerere/workspace/LanSyncWrites.kt" to 4, // 留底 sync-versions/ 恢复：先 notify 再从 .rikkihub-tmp- 临时文件原子替换；清理临时文件与过期留底（应用私有目录）
        "workspace/src/main/java/me/rerere/workspace/LocalWorkspaceBackend.kt" to 1, // 设备目录占位说明
        "workspace/src/main/java/me/rerere/workspace/RootfsInstaller.kt" to 19, // linux/ 与共享 rootfs 下载缓存/原子切换
        "workspace/src/main/java/me/rerere/workspace/RootfsPatcher.kt" to 4, // linux/ 补丁与 xdg-open 包装
        "workspace/src/main/java/me/rerere/workspace/WorkspaceArchiveExtractor.kt" to 5, // 只新建
        "workspace/src/main/java/me/rerere/workspace/WorkspaceBatchDelete.kt" to 3, // 已通知
        "workspace/src/main/java/me/rerere/workspace/WorkspaceDeviceFileAccess.kt" to 1, // 设备目录
        "workspace/src/main/java/me/rerere/workspace/WorkspaceFileSystem.kt" to 20, // 成果投射先写临时文件，覆盖前通知并复核旧哈希，新建不覆盖，删除走原有通知。
        "workspace/src/main/java/me/rerere/workspace/WorkspaceManager.kt" to 3, // 删整个工作区、临时目录（其余委托 WorkspaceSafeDelete）
        "workspace/src/main/java/me/rerere/workspace/WorkspaceRuntimeTxn.kt" to 4, // 共享/独立 linux/ 原子目录切换与事务恢复
        "workspace/src/main/java/me/rerere/workspace/WorkspaceSafeDelete.kt" to 5, // 符号链接安全递归删工具（FILES 调用方已通知）
        "workspace/src/main/java/me/rerere/workspace/WorkspaceTextSnapshot.kt" to 3, // 原子保存，调用方已通知
        "workspace/src/main/java/me/rerere/workspace/WorkspaceTransfer.kt" to 3, // 已通知；拷贝只新建
        "workspace/src/main/java/me/rerere/workspace/WorkspaceTreeImport.kt" to 3, // 只新建
        "workspace/src/main/java/me/rerere/workspace/WorkspaceUrlHandoff.kt" to 3, // cacheDir 内 URL 移交令牌文件
        "workspace/src/main/java/me/rerere/workspace/ssh/RoutingWorkspaceBackend.kt" to 1, // 跨后端传输的暂存目录清理，落盘走目标 backend 的 importFromHost
        "workspace/src/main/java/me/rerere/workspace/ssh/SshFolderTransfer.kt" to 12, // 转为本地的暂存区与基线文件、外部临时文件；同步回电脑改手机 files/ 的冲突改名、拉回覆盖、删除均先 WorkspaceChanges.notify
        "workspace/src/main/java/me/rerere/workspace/ssh/SshWorkspaceBackend.kt" to 12, // 非作品直连 SFTP 临时文件及导入导出。成果投射先校验临时文件与目标摘要，作品走镜像路径。
        "workspace/src/main/java/me/rerere/workspace/ssh/SyncedBookSshBackend.kt" to 21, // 拉取/单文件轮询流式落外部临时文件再替换镜像：删除/覆盖前经 beforePullReplaces 让历史补存当前版，事后 onRemotePulled 扫描；外部临时文件、未推送拒写回滚备份与空目录恢复、同步状态文件失效与冲突符号链接清理
    )

    @Test
    fun `every raw write in workspace code has been reviewed for version history`() {
        val repo = File("").absoluteFile.let { if (File(it, "workspace").isDirectory) it else it.parentFile }
        val scanned = listOf(
            "workspace/src/main/java/me/rerere/workspace",
            "lansync/src/main/java/me/rerere/lansync",
            "app/src/main/java/me/rerere/rikkihub/data/book",
            "app/src/main/java/me/rerere/rikkihub/data/repository/WorkspaceRepository.kt",
            "app/src/main/java/me/rerere/rikkihub/data/files/FileManagerService.kt",
            "app/src/main/java/me/rerere/rikkihub/data/provider/WorkspaceDocumentsProvider.kt",
        ).flatMap { path -> File(repo, path).walkTopDown().filter { it.extension == "kt" }.toList() }
        val found = scanned
            .associate { it.relativeTo(repo).invariantSeparatorsPath to rawWrite.findAll(it.readText()).count() }
            .filterValues { it > 0 }
        assertEquals(reviewed, found.toSortedMap())
    }
}
