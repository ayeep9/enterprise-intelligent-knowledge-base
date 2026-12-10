package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.common.storage.StorageException;
import com.enterprise.kb.common.storage.UploadPartInfo;
import com.enterprise.kb.document.config.UploadProperties;
import com.enterprise.kb.document.dto.DocumentDownload;
import com.enterprise.kb.document.dto.DocumentResponse;
import com.enterprise.kb.document.dto.DocumentUpdateRequest;
import com.enterprise.kb.document.dto.PartUploadResponse;
import com.enterprise.kb.document.dto.UploadCheckRequest;
import com.enterprise.kb.document.dto.UploadCheckResponse;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.entity.KbUploadTask;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.mapper.KbUploadTaskMapper;
import com.enterprise.kb.vector.service.VectorDeleteService;
import com.enterprise.kb.storage.StorageProperties;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 文档服务：分片上传（含秒传、断点续传）、简单上传、元数据管理。
 *
 * <p><b>权限模型是双层的</b>：Controller 层的 {@code @PreAuthorize} 只回答
 * "这个人有没有文档上传这个功能权限"；本服务再回答
 * "这个人对<b>这个知识库</b>有没有写权限"。两者缺一不可——只有前者的话，
 * 任何一个拥有 doc:upload 的用户都能往别人的私有知识库里塞文件。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentService {

    /** 对象键中的月份分段格式，避免单目录对象过多 */
    private static final DateTimeFormatter MONTH_FORMATTER = DateTimeFormatter.ofPattern("yyyyMM");

    /** 【P6-02/D11】上传冲突埋点：type=instant（秒传命中）/ overwrite（请求覆盖）/ overwrite_replaced（已替换）/ dedup（并发去重） */
    private static final String UPLOAD_CONFLICT_METRIC = "app.upload.conflict";

    /** 常见扩展名到 MIME 的映射，用于对象存储的 Content-Type */
    private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(
            Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("txt", "text/plain"),
            Map.entry("md", "text/markdown"),
            Map.entry("csv", "text/csv"),
            Map.entry("json", "application/json"),
            Map.entry("xml", "application/xml"),
            Map.entry("html", "text/html"),
            Map.entry("htm", "text/html"),
            Map.entry("rtf", "application/rtf"));

    private final KbDocumentMapper documentMapper;
    private final KbUploadTaskMapper uploadTaskMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /** 【P2-07】文档计数（Redis）：上传 +1 / 删除 -1，由同步任务按差值落库 */
    private final DocCountRedisStore docCountRedisStore;
    private final KbMembershipService kbMembershipService;
    private final FileStorage fileStorage;
    /** 【P2-30】统一存储配置（原 MinioProperties：仅用于取桶名，业务不感知存储实现） */
    private final StorageProperties storageProperties;
    private final UploadProperties uploadProperties;
    private final DocumentParsePersistence parsePersistence;
    private final ApplicationEventPublisher eventPublisher;

    /** 【P2-16】上传成功后把文档排进解析任务队列（事务提交后执行，失败不影响上传） */
    private final DocumentParseTaskEnqueuer parseTaskEnqueuer;

    /** 【P2-21】文档正文（切片）读写出口，供更新与版本回滚共用 */
    private final DocumentTextStore documentTextStore;

    /** 【P2-21】历史版本快照：更新成功后追加一条快照（失败不影响更新） */
    private final DocSnapshotService docSnapshotService;
    private final VectorDeleteService vectorDeleteService;

    // ==================================================================
    // 分片上传
    // ==================================================================

    /**
     * 上传前检查：判定秒传、定位断点续传、或新建上传任务。
     *
     * @param request 检查请求
     * @return 检查结果
     */
    public UploadCheckResponse checkUpload(UploadCheckRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        Long kbId = request.getKbId();
        requireKnowledgeBase(kbId);
        requireKbWritePermission(userId, kbId);

        String fileName = sanitizeFileName(request.getFileName());
        String extension = extractExtension(fileName);
        validateExtension(extension);
        validateFileSize(request.getFileSize());
        String md5 = request.getFileMd5().toLowerCase(Locale.ROOT);

        // 1) 秒传：同一知识库内已存在相同 MD5 的文件，直接返回已存在的文档
        //    【P6-02/D11】overwrite=true 时跳过秒传：用户要的是"用本次上传覆盖旧文档"，
        //    直接返回旧文档会让覆盖意图丢失（旧缺陷：只能先删再传）。
        boolean overwrite = Boolean.TRUE.equals(request.getOverwrite());
        KbDocument existing = findDocumentByMd5(kbId, md5);
        if (existing != null && !overwrite) {
            MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "instant");
            log.info("命中秒传 | kbId={} | md5={} | documentId={}", kbId, md5, existing.getId());
            return UploadCheckResponse.builder()
                    .instantUpload(true)
                    .documentId(existing.getId())
                    .uploadedParts(List.of())
                    .chunkSize(0)
                    .totalChunks(0)
                    .message("知识库内已存在相同文件，秒传成功")
                    .build();
        }
        if (existing != null) {
            MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "overwrite");
            log.info("覆盖上传：跳过秒传，覆盖完成后软删除旧文档 | kbId={} | md5={} | oldDocumentId={}",
                    kbId, md5, existing.getId());
        }

        int chunkSize = resolveChunkSize(request.getChunkSize());
        int totalChunks = (int) ((request.getFileSize() + chunkSize - 1) / chunkSize);

        // 2) 断点续传：复用未过期的进行中任务
        KbUploadTask resumable = findResumableTask(kbId, md5, userId);
        if (resumable != null) {
            // 【P6-02/D11】覆盖意图以"本次请求"为准：续传任务可能来自普通上传，
            // 若本次要求覆盖，必须把标记补写回任务，completeUpload 才能执行替换。
            int desiredOverwrite = overwrite ? 1 : 0;
            if (resumable.getOverwrite() == null || resumable.getOverwrite() != desiredOverwrite) {
                resumable.setOverwrite(desiredOverwrite);
                uploadTaskMapper.updateById(resumable);
            }
            List<Integer> uploadedParts = listUploadedPartNumbers(resumable);
            log.info("断点续传 | kbId={} | md5={} | 已上传分片={}/{}",
                    kbId, md5, uploadedParts.size(), resumable.getTotalChunks());
            return UploadCheckResponse.builder()
                    .instantUpload(false)
                    .uploadId(resumable.getUploadId())
                    .objectKey(resumable.getObjectKey())
                    .uploadedParts(uploadedParts)
                    .chunkSize(resumable.getChunkSize())
                    .totalChunks(resumable.getTotalChunks())
                    .message("检测到未完成的上传任务，可从断点继续")
                    .build();
        }

        // 3) 新建上传任务
        String objectKey = buildObjectKey(kbId, md5, extension);
        String contentType = guessContentType(extension);
        String uploadId = fileStorage.initMultipartUpload(objectKey, contentType);

        KbUploadTask task = new KbUploadTask();
        task.setKbId(kbId);
        task.setUploadId(uploadId);
        task.setBucket(storageProperties.getBucket());
        task.setObjectKey(objectKey);
        task.setFileName(fileName);
        task.setFileExt(extension);
        task.setContentType(contentType);
        task.setFileSize(request.getFileSize());
        task.setFileMd5(md5);
        task.setChunkSize(chunkSize);
        task.setTotalChunks(totalChunks);
        task.setStatus(KbUploadTask.STATUS_UPLOADING);
        // 【P6-02/D11】覆盖意图随任务持久化（进程重启 / 断点续传后仍可执行覆盖）
        task.setOverwrite(overwrite ? 1 : 0);
        task.setUploaderId(userId);
        task.setExpireTime(LocalDateTime.now().plusHours(uploadProperties.getTaskExpireHours()));
        uploadTaskMapper.insert(task);

        log.info("新建分片上传任务 | kbId={} | fileName={} | size={} | totalChunks={}",
                kbId, fileName, request.getFileSize(), totalChunks);
        return UploadCheckResponse.builder()
                .instantUpload(false)
                .uploadId(uploadId)
                .objectKey(objectKey)
                .uploadedParts(List.of())
                .chunkSize(chunkSize)
                .totalChunks(totalChunks)
                .message("可以开始上传")
                .build();
    }

    /**
     * 上传单个分片。
     *
     * @param uploadId   上传ID
     * @param partNumber 分片序号，从 1 开始
     * @param file       分片数据
     * @return 分片结果
     */
    public PartUploadResponse uploadPart(String uploadId, int partNumber, MultipartFile file) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbUploadTask task = requireActiveTask(uploadId, userId);

        if (partNumber < 1 || partNumber > task.getTotalChunks()) {
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "分片序号必须在 1-" + task.getTotalChunks() + " 之间");
        }
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "分片内容不能为空");
        }
        try {
            String etag = fileStorage.uploadPart(task.getObjectKey(), uploadId, partNumber,
                    file.getInputStream(), file.getSize());
            return PartUploadResponse.builder()
                    .partNumber(partNumber)
                    .etag(etag)
                    .size(file.getSize())
                    .build();
        } catch (IOException ex) {
            throw new StorageException("读取分片数据失败：partNumber=" + partNumber, ex);
        }
    }

    /**
     * 完成分片上传：合并分片并生成文档记录。
     *
     * @param uploadId 上传ID
     * @return 文档信息
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentResponse completeUpload(String uploadId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbUploadTask task = requireActiveTask(uploadId, userId);

        // 缺片检查放在合并之前：让前端拿到"缺哪几片"，而不是一句看不懂的存储层报错
        Set<Integer> uploadedNumbers = fileStorage.listParts(task.getObjectKey(), uploadId).stream()
                .map(UploadPartInfo::partNumber)
                .collect(Collectors.toSet());
        List<Integer> missingParts = IntStream.rangeClosed(1, task.getTotalChunks())
                .filter(number -> !uploadedNumbers.contains(number))
                .boxed()
                .toList();
        if (!missingParts.isEmpty()) {
            throw new BusinessException(ResultCode.UPLOAD_PARTS_INCOMPLETE,
                    "还有 " + missingParts.size() + " 个分片未上传：" + abbreviate(missingParts));
        }

        fileStorage.completeMultipartUpload(task.getObjectKey(), uploadId);

        KbDocument document = new KbDocument();
        document.setKbId(task.getKbId());
        document.setFileName(task.getFileName());
        document.setFileExt(task.getFileExt());
        document.setContentType(task.getContentType());
        document.setFileSize(task.getFileSize());
        document.setFileMd5(task.getFileMd5());
        document.setBucket(task.getBucket());
        document.setObjectKey(task.getObjectKey());
        document.setStatus(KbDocument.STATUS_PENDING);
        document.setChunkCount(0);
        document.setUploaderId(userId);
        // 【P6-02/D11】覆盖上传：先软删同 MD5 的存活旧文档，释放唯一索引后再落库
        if (isOverwrite(task)) {
            replaceAliveDocument(task.getKbId(), task.getFileMd5(), "complete");
        }
        // 同一直传路径：并发同文件上传由唯一索引兜底，只有真正落库的那次才计数
        KbDocument saved = insertDocumentDeduped(document, task.getFileMd5());
        if (saved == document) {
            incrementDocCount(task.getKbId(), 1);
        }

        task.setStatus(KbUploadTask.STATUS_COMPLETED);
        uploadTaskMapper.updateById(task);
        // 【P2-16】上传成功即入队解析任务（幂等：同文档只保留一条任务）
        parseTaskEnqueuer.enqueueAfterUpload(saved.getId(), saved.getKbId());
        log.info("分片上传完成 | documentId={} | kbId={} | fileName={}",
                saved.getId(), saved.getKbId(), saved.getFileName());
        return DocumentResponse.of(saved);
    }

    /**
     * 中止分片上传，清理已上传分片。
     *
     * @param uploadId 上传ID
     */
    public void abortUpload(String uploadId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbUploadTask task = requireActiveTask(uploadId, userId);
        fileStorage.abortMultipartUpload(task.getObjectKey(), uploadId);
        task.setStatus(KbUploadTask.STATUS_ABORTED);
        uploadTaskMapper.updateById(task);
        log.info("已中止分片上传 | uploadId={}", uploadId);
    }

    // ==================================================================
    // 简单上传（小文件直传）
    // ==================================================================

    /**
     * 小文件直传：一次性上传整个文件（普通上传，命中秒传直接返回已存在文档）。
     *
     * @param kbId        目标知识库ID
     * @param file        上传文件
     * @param declaredMd5 客户端声明的 MD5，可为空（为空则由服务端流式计算）
     * @return 文档信息
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentResponse simpleUpload(Long kbId, MultipartFile file, String declaredMd5) {
        return simpleUpload(kbId, file, declaredMd5, false);
    }

    /**
     * 小文件直传：一次性上传整个文件。
     *
     * <p>仍会做秒传判定：命中时直接返回已存在文档，不重复占用存储；
     * {@code overwrite=true}（【P6-02/D11】）时跳过秒传，落库前把同 MD5 的存活旧文档
     * 移入回收站，从而实现"不先删也能覆盖上传"。</p>
     *
     * @param kbId        目标知识库ID
     * @param file        上传文件
     * @param declaredMd5 客户端声明的 MD5，可为空（为空则由服务端流式计算）
     * @param overwrite   是否覆盖同 MD5 的存活文档
     * @return 文档信息
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentResponse simpleUpload(Long kbId, MultipartFile file, String declaredMd5, boolean overwrite) {
        Long userId = SecurityUtils.getCurrentUserId();
        requireKnowledgeBase(kbId);
        requireKbWritePermission(userId, kbId);

        if (file == null || file.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "上传文件不能为空");
        }
        String fileName = sanitizeFileName(file.getOriginalFilename());
        String extension = extractExtension(fileName);
        validateExtension(extension);
        validateFileSize(file.getSize());

        String md5 = resolveMd5(file, declaredMd5);
        KbDocument existing = findDocumentByMd5(kbId, md5);
        if (existing != null && !overwrite) {
            MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "instant");
            log.info("直传时命中秒传 | kbId={} | md5={} | documentId={}", kbId, md5, existing.getId());
            return DocumentResponse.of(existing);
        }
        if (existing != null) {
            MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "overwrite");
            log.info("直传覆盖上传：旧文档将移入回收站 | kbId={} | md5={} | oldDocumentId={}",
                    kbId, md5, existing.getId());
        }

        String objectKey = buildObjectKey(kbId, md5, extension);
        String contentType = StringUtils.hasText(file.getContentType())
                ? file.getContentType()
                : guessContentType(extension);
        try {
            fileStorage.putObject(objectKey, file.getInputStream(), file.getSize(), contentType);
        } catch (IOException ex) {
            throw new StorageException("读取上传文件失败：" + fileName, ex);
        }

        // 【P6-02/D11】覆盖上传：对象已就绪，再把同 MD5 的存活旧文档软删，释放唯一索引
        if (overwrite) {
            replaceAliveDocument(kbId, md5, "simple");
        }

        KbDocument document = new KbDocument();
        document.setKbId(kbId);
        document.setFileName(fileName);
        document.setFileExt(extension);
        document.setContentType(contentType);
        document.setFileSize(file.getSize());
        document.setFileMd5(md5);
        document.setBucket(storageProperties.getBucket());
        document.setObjectKey(objectKey);
        document.setStatus(KbDocument.STATUS_PENDING);
        document.setChunkCount(0);
        document.setUploaderId(userId);
        // 并发同文件上传时由唯一索引兜底：落库失败方复用已存在文档，只有真正落库的请求计一次数
        KbDocument saved = insertDocumentDeduped(document, md5);
        if (saved == document) {
            incrementDocCount(kbId, 1);
            log.info("直传完成 | documentId={} | kbId={} | fileName={} | size={}",
                    document.getId(), kbId, fileName, file.getSize());
        }
        // 【P2-16】上传成功即入队解析任务（幂等：唯一键保证一文档一条任务；
        // 秒传/去重命中已存在文档时也不会产生第二条任务）
        parseTaskEnqueuer.enqueueAfterUpload(saved.getId(), saved.getKbId());
        return DocumentResponse.of(saved);
    }

    // ==================================================================
    // 元数据管理
    // ==================================================================

    /**
     * 分页查询文档。
     *
     * <p>{@code kbId} 为空时，自动收敛到当前用户<b>有权访问</b>的知识库集合内，
     * 而不是返回全库文档——数据权限必须在查询条件里体现。</p>
     *
     * @param kbId    知识库ID，可为空
     * @param keyword 文件名关键字，可为空
     * @param status  解析状态，可为空
     * @param current 页码
     * @param size    每页条数
     * @return 分页结果
     */
    public PageResult<DocumentResponse> pageDocuments(Long kbId, String keyword, Integer status,
                                                      long current, long size) {
        Long userId = SecurityUtils.getCurrentUserId();
        LambdaQueryWrapper<KbDocument> wrapper = Wrappers.<KbDocument>lambdaQuery();

        if (kbId != null) {
            requireKnowledgeBase(kbId);
            requireKbReadPermission(userId, kbId);
            wrapper.eq(KbDocument::getKbId, kbId);
        } else {
            List<Long> accessibleKbIds = kbMembershipService.listAccessibleKbIds(userId);
            if (accessibleKbIds.isEmpty()) {
                return PageResult.empty(current, size);
            }
            wrapper.in(KbDocument::getKbId, accessibleKbIds);
        }

        wrapper.like(StringUtils.hasText(keyword), KbDocument::getFileName, keyword)
                .eq(status != null, KbDocument::getStatus, status)
                .orderByDesc(KbDocument::getCreateTime);

        Page<KbDocument> page = documentMapper.selectPage(new Page<>(current, size), wrapper);
        return PageResult.of(page, DocumentResponse::of);
    }

    /**
     * 查询文档详情。
     *
     * @param id 文档ID
     * @return 文档信息
     */
    public DocumentResponse getDocument(Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireDocument(id);
        requireKbReadPermission(userId, document.getKbId());
        return DocumentResponse.of(document);
    }

    /**
     * 【P2-21】更新文档标题 / 正文，并在成功后追加一条历史版本快照。
     *
     * <p><b>正文落在哪里</b>：{@code kb_document} 只有元数据，正文存在 {@code kb_chunk}。
     * 因此"内容更新"= 用新文本替换该文档的切片（见 {@link DocumentTextStore#replaceText}），
     * 文档的 {@code chunk_count} 同步更新。</p>
     *
     * <p><b>三个刻意的取舍</b>：</p>
     * <ol>
     *     <li><b>重命名不动对象存储</b>：只改展示用的 {@code file_name}（与 {@code file_ext}），
     *         不重传、不复制 MinIO 对象——文件内容没变，换 object_key 只会制造孤立对象；</li>
     *     <li><b>重命名不重新校验扩展名</b>：本接口不改文件本体，扩展名只是标题的一部分，
     *         再次套用上传白名单会把"把标题改成 .log"这类合理操作挡在门外；</li>
     *     <li><b>快照失败不阻断更新</b>：{@link DocSnapshotService#createSnapshotQuietly} 内部
     *         捕获异常只打 error 日志，文档更新照常提交。</li>
     * </ol>
     *
     * @param id      文档ID
     * @param request 更新请求（至少包含标题或内容之一）
     * @return 更新后的文档
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentResponse updateDocument(Long id, DocumentUpdateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireDocument(id);
        requireKbWritePermission(userId, document.getKbId());
        if (!request.hasAnyChange()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请至少提供文档标题或文档内容");
        }

        boolean titleChanged = false;
        if (request.getFileName() != null && !request.getFileName().isBlank()) {
            String fileName = sanitizeFileName(request.getFileName());
            document.setFileName(fileName);
            document.setFileExt(extractExtension(fileName));
            titleChanged = true;
        }

        boolean contentChanged = false;
        if (request.getContent() != null) {
            int chunkCount = documentTextStore.replaceText(document, request.getContent());
            document.setChunkCount(chunkCount);
            contentChanged = true;
        }

        documentMapper.updateById(document);
        log.info("文档已更新 | docId={} | kbId={} | 标题变更={} | 内容变更={} | 切片数={}",
                document.getId(), document.getKbId(), titleChanged, contentChanged, document.getChunkCount());

        // 版本快照：失败不影响本次更新（内部已捕获并记录 error 日志）
        docSnapshotService.createSnapshotQuietly(document, resolveUpdateRemark(request, titleChanged, contentChanged));
        return DocumentResponse.of(document);
    }

    /**
     * 【P2-21】生成更新动作的版本备注。
     *
     * @param request        更新请求
     * @param titleChanged   标题是否变更
     * @param contentChanged 内容是否变更
     * @return 备注文本
     */
    private String resolveUpdateRemark(DocumentUpdateRequest request, boolean titleChanged, boolean contentChanged) {
        if (request.getRemark() != null && !request.getRemark().isBlank()) {
            return request.getRemark().strip();
        }
        if (titleChanged && contentChanged) {
            return "更新标题与内容";
        }
        return contentChanged ? "更新内容" : "更新标题";
    }

    /**
     * 生成预签名下载地址。
     *
     * @param id            文档ID
     * @param expireSeconds 有效期（秒），为空取配置默认值
     * @return 预签名 URL
     */
    public String generateDownloadUrl(Long id, Integer expireSeconds) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireDocument(id);
        requireKbReadPermission(userId, document.getKbId());

        int expire = (expireSeconds == null || expireSeconds <= 0)
                ? uploadProperties.getPresignedExpireSeconds()
                : Math.min(expireSeconds, 7 * 24 * 3600);
        return fileStorage.presignedGetUrl(document.getObjectKey(), expire, document.getFileName());
    }

    /**
     * 打开文档下载流（后端代理下载）。
     *
     * <p><b>与 {@link #generateDownloadUrl} 的分工</b>：预签名地址让浏览器直连对象存储，
     * 需要宿主机能访问对象存储的对外地址；容器化部署下这个地址是内部域名，
     * 浏览器访问不到，因此前端下载改走本方法——由后端读流回传，浏览器只与后端交互。</p>
     *
     * <p>权限校验与预签名路径完全一致（{@code doc:list} 功能权限 + 知识库成员读权限），
     * 不引入第二套判断。</p>
     *
     * @param id 文档ID
     * @return 下载流与元信息
     */
    public DocumentDownload openDownload(Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireDocument(id);
        requireKbReadPermission(userId, document.getKbId());
        return new DocumentDownload(
                document.getFileName(),
                document.getContentType(),
                document.getFileSize() == null ? 0L : document.getFileSize(),
                fileStorage.getObject(document.getObjectKey()));
    }

    /**
     * 删除文档的事务体（【P6-02/D7】只做软删除，保留文件本体与切片）。
     *
     * <p><b>为什么先打软删除标记</b>：解析任务是异步的，落库时使用的是"任务开始时"
     * 的文档快照；若删除先清理存储再改标记，在途解析可能在这段窗口里把切片插进来，
     * 造成孤儿切片与残留向量。因此先软删除（{@code deleted=1}），
     * 让在途解析在事务内重读时立刻读到"已删除"并放弃落库。</p>
     *
     * <p><b>D7 修正：不再物理销毁</b>。原实现同时删 MinIO 对象与 kb_chunk 切片，
     * 回收站只剩一行元数据，恢复出来是空壳。现在删除只写
     * {@code deleted=1 + delete_time=NOW()}，文件与切片保留：
     * 恢复时把元数据翻回、重置切片向量状态并重建向量即可；真正的物理清理由
     * 回收站保留期任务（{@code DocRecyclePurgeJob}）在过期后统一完成。</p>
     *
     * <p><b>向量要立刻清</b>：检索只按 kb_id 过滤后回表，向量不删就可能召回已删文档；
     * 这里发布 DELETED 事件，由监听方（事务提交后）清理该文档向量。</p>
     *
     * <p><b>调用约定</b>：本方法必须通过 {@link DocumentDeletionService} 调用，
     * 以便死锁重试发生在事务之外（每次重试拿到全新事务）。直接在类内自调用会绕过
     * Spring 代理，导致事务与重试同时失效。</p>
     *
     * @param id 文档ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteDocumentInTransaction(Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = requireDocument(id);
        requireKbWritePermission(userId, document.getKbId());

        // 1) 只打软删除标记：delete_time 是回收站保留期的可靠起点
        documentMapper.softDeleteById(id);
        // 2) 保留对象存储文件与 kb_chunk 切片 —— 回收站恢复要靠它们回填内容与向量
        incrementDocCount(document.getKbId(), -1);
        // 3) 通知向量模块清理该文档的向量（监听方在事务提交后执行，失败也不影响删除结果）
        eventPublisher.publishEvent(new DocumentChunksChangedEvent(
                id, document.getKbId(), DocumentChunksChangedEvent.ChangeType.DELETED));
        log.info("删除文档（软删除，保留文件与切片） | documentId={} | kbId={} | objectKey={} | 切片数={}",
                id, document.getKbId(), document.getObjectKey(), document.getChunkCount());
    }

    // ==================================================================
    // 内部方法
    // ==================================================================

    /**
     * 校验知识库存在。
     *
     * @param kbId 知识库ID
     */
    private void requireKnowledgeBase(Long kbId) {
        if (knowledgeBaseMapper.selectById(kbId) == null) {
            throw new BusinessException(ResultCode.KB_NOT_FOUND);
        }
    }

    /**
     * 校验当前用户对知识库有读权限。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbReadPermission(Long userId, Long kbId) {
        if (!kbMembershipService.canRead(userId, kbId)) {
            log.warn("知识库读权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    /**
     * 校验当前用户对知识库有写权限。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbWritePermission(Long userId, Long kbId) {
        if (!kbMembershipService.canWrite(userId, kbId)) {
            log.warn("知识库写权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    /**
     * 按 ID 取文档，不存在直接抛业务异常。
     *
     * @param id 文档ID
     * @return 文档实体
     */
    private KbDocument requireDocument(Long id) {
        KbDocument document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        return document;
    }

    /**
     * 按上传ID取"进行中且属于当前用户"的上传任务。
     *
     * @param uploadId 上传ID
     * @param userId   当前用户ID
     * @return 上传任务
     */
    private KbUploadTask requireActiveTask(String uploadId, Long userId) {
        KbUploadTask task = uploadTaskMapper.selectOne(Wrappers.<KbUploadTask>lambdaQuery()
                .eq(KbUploadTask::getUploadId, uploadId));
        if (task == null) {
            throw new BusinessException(ResultCode.UPLOAD_TASK_NOT_FOUND);
        }
        // 越权保护：只能操作自己发起的上传任务
        if (!userId.equals(task.getUploaderId())) {
            log.warn("尝试操作他人的上传任务 | uploadId={} | owner={} | current={}",
                    uploadId, task.getUploaderId(), userId);
            throw new BusinessException(ResultCode.UPLOAD_TASK_NOT_FOUND);
        }
        if (task.getStatus() == null || task.getStatus() != KbUploadTask.STATUS_UPLOADING) {
            throw new BusinessException(ResultCode.UPLOAD_TASK_NOT_FOUND, "上传任务已结束，请重新发起上传");
        }
        if (task.getExpireTime() != null && task.getExpireTime().isBefore(LocalDateTime.now())) {
            task.setStatus(KbUploadTask.STATUS_EXPIRED);
            uploadTaskMapper.updateById(task);
            throw new BusinessException(ResultCode.UPLOAD_TASK_NOT_FOUND, "上传任务已过期，请重新发起上传");
        }
        return task;
    }

    /**
     * 查询知识库内相同 MD5 的未删除文档。
     *
     * @param kbId 知识库ID
     * @param md5  文件 MD5
     * @return 文档或 null
     */
    private KbDocument findDocumentByMd5(Long kbId, String md5) {
        return documentMapper.selectOne(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getKbId, kbId)
                .eq(KbDocument::getFileMd5, md5)
                .orderByAsc(KbDocument::getId)
                .last("limit 1"));
    }

    /**
     * 插入文档；若并发同文件上传撞唯一索引，则复用已存在的存活文档（幂等，保持秒传语义）。
     *
     * <p>数据库唯一索引 {@code uk_kb_alive_file_md5(kb_id, alive_file_md5)} 是"先查后插"竞态的
     * 并发兜底：多个请求同时通过前置查询时只有一个能落库，失败方拿到 1062。这里把它翻译成
     * "复用赢家文档"，于是所有并发调用方都拿到同一个文档ID，不会向用户抛唯一键错误
     * （与知识库 / sys 三表的 1062 → 业务语义翻译同构，区别是按业务要求此处返回成功而非报错）。</p>
     *
     * <p><b>为什么重查要带 LOCK IN SHARE MODE（当前读 + 共享锁）</b>：
     * MySQL 默认 REPEATABLE READ 下普通 SELECT 复用事务较早的一致性快照，可能看不到刚提交的赢家行，
     * 因此必须用当前读；但这里<b>不能</b>用 {@code FOR UPDATE} —— INSERT 撞唯一键后事务已持有该索引项的
     * 共享锁，再请求排他锁会形成"共享锁升级"死锁（并发失败方之间互相等待），
     * 共享锁当前读既能读到最新已提交行，又与已持有的锁兼容。</p>
     *
     * @param document 待插入文档（kbId、fileMd5 等已填充）
     * @param md5      文件内容 MD5
     * @return 实际生效的文档：本请求真正落库时返回入参实例，并发复用场景返回已存在的赢家文档
     */
    private KbDocument insertDocumentDeduped(KbDocument document, String md5) {
        try {
            documentMapper.insert(document);
            return document;
        } catch (DuplicateKeyException ex) {
            KbDocument winner = documentMapper.selectOne(Wrappers.<KbDocument>lambdaQuery()
                    .eq(KbDocument::getKbId, document.getKbId())
                    .eq(KbDocument::getFileMd5, md5)
                    .orderByAsc(KbDocument::getId)
                    .last("limit 1 LOCK IN SHARE MODE"));
            if (winner == null) {
                // 唯一键冲突必然存在对应的存活行；走到这里说明数据异常，保持原始异常语义
                throw ex;
            }
            log.info("并发秒传去重命中（复用已存在文档） | kbId={} | md5={} | documentId={}",
                    document.getKbId(), md5, winner.getId());
            MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "dedup");
            return winner;
        }
    }

    /**
     * 【P6-02/D11】上传任务是否要求覆盖同 MD5 的存活文档。
     *
     * @param task 上传任务
     * @return true = 覆盖
     */
    private boolean isOverwrite(KbUploadTask task) {
        return task.getOverwrite() != null && task.getOverwrite() == 1;
    }

    /**
     * 【P6-02/D11】把同知识库同 MD5 的存活文档移入回收站，为覆盖上传释放唯一索引。
     *
     * <p>只做软删除（保留文件与切片，可在回收站恢复），并发出 DELETED 事件清理旧向量、
     * 扣减文档计数——语义与用户手动删除一致，不引入第二套删除逻辑。</p>
     *
     * <p>对象键相同（{@code kb/{kbId}/{yyyyMM}/{md5}.{ext}}）：新旧文档指向同一个对象，
     * 内容本就一致，因此不删对象存储文件。</p>
     *
     * @param kbId   知识库ID
     * @param md5    文件内容 MD5
     * @param source 调用来源（complete / simple，仅用于日志与埋点区分）
     */
    private void replaceAliveDocument(Long kbId, String md5, String source) {
        KbDocument previous = findDocumentByMd5(kbId, md5);
        if (previous == null) {
            return;
        }
        documentMapper.softDeleteById(previous.getId());
        // 【P6-02/D7+D11】旧文档的切片要留着（可恢复），但 Milvus 向量必须立刻清掉：
        // 向量命中后回表只按 chunkId 取正文，文档是否 deleted 并不参与过滤，
        // 不清向量会让"被覆盖的旧内容"继续出现在检索结果里。
        vectorDeleteService.vectorBatchDelete(previous.getId(), kbId, List.of());
        incrementDocCount(kbId, -1);
        eventPublisher.publishEvent(new DocumentChunksChangedEvent(
                previous.getId(), kbId, DocumentChunksChangedEvent.ChangeType.DELETED));
        MetricsRegistry.increment(UPLOAD_CONFLICT_METRIC, "type", "overwrite_replaced");
        log.info("覆盖上传：旧文档已移入回收站 | source={} | kbId={} | md5={} | oldDocumentId={}",
                source, kbId, md5, previous.getId());
    }

    /**
     * 查询可续传的上传任务。
     *
     * @param kbId   知识库ID
     * @param md5    文件 MD5
     * @param userId 上传人ID
     * @return 上传任务或 null
     */
    private KbUploadTask findResumableTask(Long kbId, String md5, Long userId) {
        KbUploadTask task = uploadTaskMapper.selectOne(Wrappers.<KbUploadTask>lambdaQuery()
                .eq(KbUploadTask::getKbId, kbId)
                .eq(KbUploadTask::getFileMd5, md5)
                .eq(KbUploadTask::getUploaderId, userId)
                .eq(KbUploadTask::getStatus, KbUploadTask.STATUS_UPLOADING)
                .orderByDesc(KbUploadTask::getId)
                .last("limit 1"));
        if (task == null) {
            return null;
        }
        if (task.getExpireTime() != null && task.getExpireTime().isBefore(LocalDateTime.now())) {
            // 过期任务标记失效并放弃复用，让流程走"新建任务"分支
            task.setStatus(KbUploadTask.STATUS_EXPIRED);
            uploadTaskMapper.updateById(task);
            return null;
        }
        return task;
    }

    /**
     * 查询上传任务已成功上传的分片序号（以对象存储为权威状态）。
     *
     * @param task 上传任务
     * @return 分片序号列表
     */
    private List<Integer> listUploadedPartNumbers(KbUploadTask task) {
        return fileStorage.listParts(task.getObjectKey(), task.getUploadId()).stream()
                .map(UploadPartInfo::partNumber)
                .sorted()
                .toList();
    }

    /**
     * 生成对象键：{@code kb/{kbId}/{yyyyMM}/{md5}.{ext}}。
     *
     * <p>用 MD5 作为文件名，天然实现"同一文件只存一份"；
     * 按月分目录避免单目录对象数量过大。</p>
     *
     * @param kbId      知识库ID
     * @param md5       文件 MD5
     * @param extension 扩展名
     * @return 对象键
     */
    private String buildObjectKey(Long kbId, String md5, String extension) {
        String month = LocalDateTime.now().format(MONTH_FORMATTER);
        return "kb/" + kbId + "/" + month + "/" + md5 + (extension.isEmpty() ? "" : "." + extension);
    }

    /**
     * 解析分片大小：优先用客户端指定值，并保证不小于默认值（S3 协议限制）。
     *
     * @param requested 客户端请求的分片大小，可为空
     * @return 实际分片大小
     */
    private int resolveChunkSize(Integer requested) {
        int defaultSize = uploadProperties.getDefaultChunkSize();
        if (requested == null || requested <= 0) {
            return defaultSize;
        }
        if (requested < defaultSize) {
            throw new BusinessException(ResultCode.UPLOAD_CHUNK_SIZE_INVALID,
                    "分片大小不能小于 " + defaultSize + " 字节");
        }
        return requested;
    }

    /**
     * 校验扩展名在白名单内。
     *
     * @param extension 扩展名
     */
    private void validateExtension(String extension) {
        if (extension.isEmpty() || !uploadProperties.getAllowedExtensions().contains(extension)) {
            throw new BusinessException(ResultCode.FILE_TYPE_NOT_ALLOWED,
                    "不支持的文件类型，允许的类型：" + String.join(", ", uploadProperties.getAllowedExtensions()));
        }
    }

    /**
     * 校验文件大小。
     *
     * @param fileSize 文件字节数
     */
    private void validateFileSize(long fileSize) {
        if (fileSize > uploadProperties.getMaxFileSize()) {
            throw new BusinessException(ResultCode.FILE_SIZE_EXCEEDED,
                    "文件大小不能超过 " + (uploadProperties.getMaxFileSize() / 1024 / 1024) + "MB");
        }
    }

    /**
     * 解析文件 MD5：客户端已给且格式正确则直接采用，否则流式计算。
     *
     * @param file        上传文件
     * @param declaredMd5 客户端声明的 MD5
     * @return 32 位小写 MD5
     */
    private String resolveMd5(MultipartFile file, String declaredMd5) {
        if (StringUtils.hasText(declaredMd5) && declaredMd5.matches("^[a-fA-F0-9]{32}$")) {
            return declaredMd5.toLowerCase(Locale.ROOT);
        }
        try {
            // 流式计算，不把整个文件读进内存
            return DigestUtils.md5DigestAsHex(file.getInputStream());
        } catch (IOException ex) {
            throw new StorageException("计算文件 MD5 失败", ex);
        }
    }

    /**
     * 清洗文件名：去掉路径部分，防止 {@code ../} 之类的路径穿越。
     *
     * @param rawFileName 原始文件名
     * @return 安全文件名
     */
    private String sanitizeFileName(String rawFileName) {
        if (!StringUtils.hasText(rawFileName)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "文件名不能为空");
        }
        String name = rawFileName.replace('\\', '/');
        int slashIndex = name.lastIndexOf('/');
        if (slashIndex >= 0) {
            name = name.substring(slashIndex + 1);
        }
        return name.trim();
    }

    /**
     * 提取小写扩展名（不含点）。
     *
     * @param fileName 文件名
     * @return 扩展名，无扩展名时返回空串
     */
    private String extractExtension(String fileName) {
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dotIndex + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * 根据扩展名推断 MIME 类型。
     *
     * @param extension 扩展名
     * @return MIME 类型
     */
    private String guessContentType(String extension) {
        return CONTENT_TYPES.getOrDefault(extension, "application/octet-stream");
    }

    /**
     * 【P2-07】记录知识库文档计数变化（改为仅写 Redis，不再同步更新知识库主行）。
     *
     * <p><b>为什么改</b>：P2-06 压测显示，同一知识库并发上传时每次请求都
     * {@code UPDATE kb_knowledge_base SET doc_count = doc_count + 1}，对知识库主行持续加排他锁，
     * 32 并发下 P95 达 4.8s、QPS 下降约 70%（热点行争抢）。改为 Redis 累加后，
     * 上传/删除链路不再触碰知识库主行，锁争抢随之消失。</p>
     *
     * <p>数据库 {@code doc_count} 由 {@code DocCountSyncService} 定时按"Redis − 数据库"的差值落库，
     * 保证最终一致（允许短暂不一致）。Redis 不可用时仅告警，不影响文档操作。</p>
     *
     * @param kbId  知识库ID
     * @param delta 增量，+1（新增）或 -1（删除）
     */
    private void incrementDocCount(Long kbId, int delta) {
        docCountRedisStore.increase(kbId, delta);
    }

    /**
     * 精简列表展示，避免提示信息过长。
     *
     * @param numbers 数字列表
     * @return 展示文本
     */
    private String abbreviate(List<Integer> numbers) {
        if (numbers.size() <= 10) {
            return numbers.toString();
        }
        return numbers.subList(0, 10) + " 等 " + numbers.size() + " 个";
    }
}

