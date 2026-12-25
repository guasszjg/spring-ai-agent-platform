package com.shimeta.repository;

import com.shimeta.model.KnowledgeFigureRecognition;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface KnowledgeFigureRecognitionRepository extends JpaRepository<KnowledgeFigureRecognition, String> {

    Optional<KnowledgeFigureRecognition> findBySha256AndRecognizerAndRecognizerModelAndPromptVersion(
            String sha256, String recognizer, String recognizerModel, String promptVersion);
}
