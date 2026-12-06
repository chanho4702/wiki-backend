package com.platform.wikibackend.admin;

import com.platform.wikibackend.attachment.AttachmentObjectInventory;
import com.platform.wikibackend.attachment.ListedObject;

import java.time.Instant;
import java.util.TreeMap;
import java.util.function.Predicate;

/** 테스트용 버킷 — S3처럼 키 오름차순으로 흘린다. */
class InMemoryObjectInventory implements AttachmentObjectInventory {

    private final String bucket;
    private final TreeMap<String, ListedObject> objects = new TreeMap<>();

    InMemoryObjectInventory(String bucket) {
        this.bucket = bucket;
    }

    void put(String key, long size, Instant lastModified) {
        objects.put(key, new ListedObject(key, size, lastModified));
    }

    private RuntimeException failure;

    void clear() {
        objects.clear();
        failure = null;
    }

    /** 다음 목록 조회가 이 예외로 실패한다(S3 장애 재현). */
    void failWith(RuntimeException e) {
        failure = e;
    }

    @Override
    public String bucket() {
        return bucket;
    }

    @Override
    public void forEachObject(Predicate<ListedObject> sink) {
        if (failure != null) throw failure;
        for (ListedObject o : objects.values()) {
            if (!sink.test(o)) return;
        }
    }
}
