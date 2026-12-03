package be.icc.metamind.document;

import java.util.List;

import be.icc.metamind.institution.InstitutionEntity;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DocumentRepository extends JpaRepository<DocumentEntity, Long> {
	/**
	 * Documents candidats pour un terme deja normalise (voir {@link SearchText}), jamais
	 * sur le texte integral.
	 *
	 * search_vector reprend titre, resume, classification, mots-cles, auteurs et les
	 * traductions de la notice, sans accents ni majuscules : quelques ko par document, contre
	 * 75 ko en moyenne pour le texte extrait. Balayer le texte integral imposait un LIKE sur
	 * une douzaine de megaoctets a chaque recherche, soit une quarantaine de secondes.
	 * Les colonnes d'origine restent consultees pour un document pas encore indexe.
	 */
	@Query("""
			select distinct new be.icc.metamind.document.DocumentSummary(
				d.id, d.fileName, d.filePath, d.coverImagePath, d.status, d.visibility, i.id, i.name,
				case when d.extractedText is null or length(d.extractedText) = 0 then false else true end)
			from DocumentEntity d
			join d.institution i
			left join MetadataEntity m on m.document = d
			left join DocumentAuthorEntity da on da.document = d
			left join da.author a
			left join DocumentKeywordEntity dk on dk.document = d
			left join dk.keyword k
			where lower(coalesce(m.titre, '')) like lower(concat('%', :search, '%'))
			   or lower(coalesce(a.fullName, '')) like lower(concat('%', :search, '%'))
			   or lower(coalesce(k.libelle, '')) like lower(concat('%', :search, '%'))
			   or coalesce(d.searchVector, '') like concat('%', :search, '%')
			""")
	List<DocumentSummary> search(@Param("search") String search);

	/** Index de recherche de quelques documents, pour verifier chaque terme et classer les resultats. */
	@Query("select d.id, d.searchVector from DocumentEntity d where d.id in :ids")
	List<Object[]> findSearchVectors(@Param("ids") List<Long> ids);

	@Query("select d.id from DocumentEntity d order by d.id")
	List<Long> findAllIds();

	/** Tous les documents, sans le texte extrait. Reserve a la vue globale de l'administrateur. */
	@Query("""
			select new be.icc.metamind.document.DocumentSummary(
				d.id, d.fileName, d.filePath, d.coverImagePath, d.status, d.visibility, i.id, i.name,
				case when d.extractedText is null or length(d.extractedText) = 0 then false else true end)
			from DocumentEntity d
			join d.institution i
			""")
	List<DocumentSummary> findSummaries();

	/** Documents d'une institution, sans le texte extrait. */
	@Query("""
			select new be.icc.metamind.document.DocumentSummary(
				d.id, d.fileName, d.filePath, d.coverImagePath, d.status, d.visibility, i.id, i.name,
				case when d.extractedText is null or length(d.extractedText) = 0 then false else true end)
			from DocumentEntity d
			join d.institution i
			where i.id = :institutionId
			""")
	List<DocumentSummary> findSummariesByInstitution(@Param("institutionId") Long institutionId);

	/** Documents du catalogue public : publies et en acces public. */
	@Query("""
			select new be.icc.metamind.document.DocumentSummary(
				d.id, d.fileName, d.filePath, d.coverImagePath, d.status, d.visibility, i.id, i.name,
				case when d.extractedText is null or length(d.extractedText) = 0 then false else true end)
			from DocumentEntity d
			join d.institution i
			where d.status = be.icc.metamind.document.DocumentStatus.PUBLIE
			  and d.visibility = be.icc.metamind.document.DocumentVisibility.PUBLIC
			""")
	List<DocumentSummary> findPublishedSummaries();

	/** Documents visibles par un utilisateur connecte : ceux de son institution, plus les publics. */
	@Query("""
			select new be.icc.metamind.document.DocumentSummary(
				d.id, d.fileName, d.filePath, d.coverImagePath, d.status, d.visibility, i.id, i.name,
				case when d.extractedText is null or length(d.extractedText) = 0 then false else true end)
			from DocumentEntity d
			join d.institution i
			where d.status <> be.icc.metamind.document.DocumentStatus.SUPPRIME
			  and (i.id = :institutionId
			       or (d.status = be.icc.metamind.document.DocumentStatus.PUBLIE
			           and d.visibility = be.icc.metamind.document.DocumentVisibility.PUBLIC))
			""")
	List<DocumentSummary> findSummariesVisibleForInstitution(@Param("institutionId") Long institutionId);

	/**
	 * Le traitement asynchrone ne doit jamais ressusciter une suppression logique
	 * intervenue entre le lancement du traitement et sa fin.
	 */
	@Modifying
	@Query("""
			update DocumentEntity d
			set d.status = be.icc.metamind.document.DocumentStatus.EXTRACTION
			where d.id = :documentId
			  and d.status <> be.icc.metamind.document.DocumentStatus.SUPPRIME
			""")
	int markProcessingIfNotDeleted(@Param("documentId") Long documentId);

	@Modifying
	@Query("""
			update DocumentEntity d
			set d.extractedText = :extractedText,
			    d.coverImagePath = :coverImagePath,
			    d.status = be.icc.metamind.document.DocumentStatus.EN_ATTENTE
			where d.id = :documentId
			  and d.status <> be.icc.metamind.document.DocumentStatus.SUPPRIME
			""")
	int completeProcessingIfNotDeleted(
			@Param("documentId") Long documentId,
			@Param("extractedText") String extractedText,
			@Param("coverImagePath") String coverImagePath
	);

	@Modifying
	@Query("""
			update DocumentEntity d
			set d.status = be.icc.metamind.document.DocumentStatus.ECHEC
			where d.id = :documentId
			  and d.status <> be.icc.metamind.document.DocumentStatus.SUPPRIME
			""")
	int markFileUnreadableIfNotDeleted(@Param("documentId") Long documentId);

	/** Documents importes sous ce nom de fichier, pour leur rattacher un fichier perdu. */
	@Query("select d.id from DocumentEntity d where d.fileName = :fileName")
	List<Long> findIdsByFileName(@Param("fileName") String fileName);

	long countByInstitution(InstitutionEntity institution);

	long countByStatus(DocumentStatus status);

	long countByInstitutionAndStatus(InstitutionEntity institution, DocumentStatus status);

	long countByVisibility(DocumentVisibility visibility);

	long countByInstitutionAndVisibility(InstitutionEntity institution, DocumentVisibility visibility);
}
