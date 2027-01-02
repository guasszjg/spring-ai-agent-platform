package com.shimeta.service;

/** 深度检索设置已被别人改过 */
public class VerifiedPolicyConflictException extends RuntimeException {
    public VerifiedPolicyConflictException() {
        super("深度检索设置已被其他人修改，请重新加载后再发布");
    }
}