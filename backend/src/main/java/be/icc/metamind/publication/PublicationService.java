package be.icc.metamind.publication;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import be.icc.metamind.api.ApiException;
import be.icc.metamind.api.ClientIpResolver;
import be.icc.metamind.api.PageResponse;
import be.icc.metamind.document.AuditLogEntity;
import be.icc.metamind.document.AuditLogRepository;
import be.icc.metamind.document.AuthorEntity;
import be.icc.metamind.document.AuthorRepository;
import be.icc.metamind.document.DocumentAuthorEntity;
import be.icc.metamind.document.DocumentAuthorRepository;
import be.icc.metamind.document.DocumentEntity;
import be.icc.metamind.document.DocumentKeywordEntity;
import be.icc.metamind.document.DocumentKeywordRepository;
import be.icc.metamind.document.DocumentRepository;
import be.icc.metamind.document.DocumentStatus;
import be.icc.metamind.document.DocumentSummary;
import be.icc.metamind.document.SearchText;
import be.icc.metamind.document.DocumentUploadService;
import be.icc.metamind.document.DocumentCoverService;
import be.icc.metamind.document.DocumentFileService;
import be.icc.metamind.document.DocumentUploadService.ImportedDocument;
import be.icc.metamind.document.DocumentUploadService.StoredFile;
import be.icc.metamind.document.DocumentUploadService.StoredImage;
import be.icc.metamind.document.DocumentImportedEvent;
import be.icc.metamind.document.DocumentVisibility;
import be.icc.metamind.document.KeywordEntity;
import be.icc.metamind.document.KeywordRepository;
import be.icc.metamind.document.MetadataEntity;
import be.icc.metamind.document.MetadataRepository;
import be.icc.metamind.document.MetadataStatus;
import be.icc.metamind.user.LibrarianActions;
import be.icc.metamind.user.UserEntity;
import be.icc.metamind.user.UserRole;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class PublicationService {
	private final DocumentRepository documentRepository;
	private final MetadataRepository metadataRepository;
	private final AuthorRepository authorRepository;
	private final KeywordRepository keywordRepository;
	private final DocumentAuthorRepository documentAuthorRepository;
	private final DocumentKeywordRepository documentKeywordRepository;
	private final DocumentUploadService documentUploadService;
	private final DocumentCoverService documentCoverService;
	private final DocumentFileService documentFileService;
	private final ApplicationEventPublisher eventPublisher;
	private final AuditLogRepository auditLogRepository;

	public PublicationService(
			DocumentRepository documentRepository,
			MetadataRepository metadataRepository,
			AuthorRepository authorRepository,
			KeywordRepository keywordRepository,
			DocumentAuthorRepository documentAuthorRepository,
			DocumentKeywordRepository documentKeywordRepository,
			DocumentUploadService documentUploadService,
			DocumentCoverService documentCoverService,
			DocumentFileService documentFileService,
			ApplicationEventPublisher eventPublisher,
			AuditLogRepository auditLogRepository
	) {
		this.documentRepository = documentRepository;
		this.metadataRepository = metadataRepository;
		this.authorRepository = authorRepository;
		this.keywordRepository = keywordRepository;
		this.documentAuthorRepository = documentAuthorRepository;
		this.documentKeywordRepository = documentKeywordRepository;
		this.documentUploadService = documentUploadService;
		this.documentCoverService = documentCoverService;
		this.documentFileService = documentFileService;
		this.eventPublisher = eventPublisher;
		this.auditLogRepository = auditLogRepository;
	}

	@Transactional(readOnly = true)
	public List<PublicationResponse> findPublications(String search, UserEntity currentUser) {
		String value = Optional.ofNullable(search).orElse("").trim();
		List<String> terms = SearchText.terms(value);
		List<DocumentSummary> documents = value.isBlank()
				? visibleDocuments(currentUser)
				: searchCandidates(terms);

		return matchAndRank(toResponses(documents.stream()
				.filter(document -> document.status() != DocumentStatus.SUPPRIME)
				.filter(document -> isVisibleFor(document, currentUser))
				.toList()), terms, value);
	}

	/**
	 * Convertit une liste de documents en une seule passe.
	 *
	 * La conversion unitaire interrogeait la base trois fois par document (metadonnees,
	 * auteurs, mots-cles) : plus de trois cents requetes pour afficher le catalogue.
	 * Les donnees liees sont ici chargees en trois requetes au total.
	 */
	private List<PublicationResponse> toResponses(List<DocumentSummary> documents) {
		if (documents.isEmpty()) {
			return List.of();
		}
		List<Long> ids = documents.stream().map(DocumentSummary::id).toList();

		Map<Long, MetadataEntity> metadataByDocument = metadataRepository.findForDocuments(ids).stream()
				.collect(Collectors.toMap(metadata -> metadata.getDocument().getId(), metadata -> metadata, (first, second) -> first));

		Map<Long, String> authorsByDocument = documentAuthorRepository.findForDocuments(ids).stream()
				.collect(Collectors.groupingBy(
						link -> link.getDocument().getId(),
						Collectors.mapping(link -> link.getAuthor().getFullName(), Collectors.joining(", "))));

		Map<Long, List<String>> keywordsByDocument = documentKeywordRepository.findForDocuments(ids).stream()
				.collect(Collectors.groupingBy(
						link -> link.getDocument().getId(),
						Collectors.mapping(link -> link.getKeyword().getLibelle(), Collectors.toList())));

		return documents.stream()
				.map(document -> PublicationResponse.from(
						document,
						metadataByDocument.get(document.id()),
						authorsByDocument.getOrDefault(document.id(), ""),
						keywordsByDocument.getOrDefault(document.id(), List.of())))
				.toList();
	}

	/** Documents que cet utilisateur a le droit de voir, selectionnes par la base. */
	private List<DocumentSummary> visibleDocuments(UserEntity currentUser) {
		if (currentUser == null) {
			return documentRepository.findPublishedSummaries();
		}
		if (currentUser.getRole() == UserRole.ADMIN) {
			return documentRepository.findSummaries();
		}
		return documentRepository.findSummariesVisibleForInstitution(currentUser.getInstitution().getId());
	}

	/** Documents que cet utilisateur peut gerer : tous pour l'administrateur, sinon ceux de son institution. */
	private List<DocumentSummary> managedDocuments(UserEntity currentUser) {
		if (currentUser.getRole() == UserRole.ADMIN) {
			return documentRepository.findSummaries();
		}
		return documentRepository.findSummariesByInstitution(currentUser.getInstitution().getId());
	}

	@Transactional(readOnly = true)
	public PageResponse<PublicationResponse> findDocumentsPage(String search, DocumentStatus status, int page, int size, UserEntity currentUser) {
		return findDocumentsPage(search, status, null, null, null, null, null, page, size, currentUser);
	}

	@Transactional(readOnly = true)
	public PageResponse<PublicationResponse> findDocumentsPage(
			String search,
			DocumentStatus status,
			LocalDate startDate,
			LocalDate endDate,
			Long institutionId,
			String sort,
			String direction,
			int page,
			int size,
			UserEntity currentUser
	) {
		String value = Optional.ofNullable(search).orElse("").trim();
		List<String> terms = SearchText.terms(value);
		List<DocumentSummary> documents = value.isBlank()
				? managedDocuments(currentUser)
				: searchCandidates(terms);

		List<PublicationResponse> matching = matchAndRank(toResponses(documents.stream()
				.filter(document -> isInManagementScope(document, currentUser))
				.filter(document -> canFilterInstitution(document, institutionId, currentUser))
				.filter(document -> status == null || document.status() == status)
				.toList()), terms, value);
		// Sans tri demande, une recherche garde l'ordre de pertinence.
		boolean keepRanking = !terms.isEmpty() && Optional.ofNullable(sort).orElse("").isBlank();
		List<PublicationResponse> responses = matching.stream()
				.filter(publication -> startDate == null || publication.publicationDate() != null && !publication.publicationDate().isBefore(startDate))
				.filter(publication -> endDate == null || publication.publicationDate() != null && !publication.publicationDate().isAfter(endDate))
				.sorted(keepRanking ? (left, right) -> 0 : documentComparator(sort, direction))
				.toList();
		return PageResponse.from(responses, page, size);
	}

	private boolean canFilterInstitution(DocumentSummary document, Long institutionId, UserEntity currentUser) {
		if (currentUser.getRole() != UserRole.ADMIN) {
			return true;
		}
		return institutionId == null || document.institutionId().equals(institutionId);
	}

	private Comparator<PublicationResponse> documentComparator(String sort, String direction) {
		Comparator<PublicationResponse> comparator = switch (Optional.ofNullable(sort).orElse("").trim().toLowerCase()) {
			case "titre", "title" -> Comparator.comparing(publication -> cleanSortValue(publication.title()));
			case "date", "date_publication", "publication_date" -> Comparator.comparing(
					PublicationResponse::publicationDate,
					Comparator.nullsLast(Comparator.naturalOrder())
			);
			default -> Comparator.comparing(PublicationResponse::id);
		};
		if ("desc".equalsIgnoreCase(Optional.ofNullable(direction).orElse(""))) {
			return comparator.reversed();
		}
		return comparator;
	}

	private String cleanSortValue(String value) {
		return value == null ? "" : value.toLowerCase();
	}

	@Transactional(readOnly = true)
	public PublicationResponse findPublication(long id, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		if (!isVisibleFor(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Cette publication n'est pas accessible avec ce compte.");
		}
		return toResponse(document);
	}

	@Transactional(readOnly = true)
	public List<PublicationResponse> findPublicSearch(String search, String author) {
		return buildPublicSearch(search, author, null, null, null, null);
	}

	@Transactional(readOnly = true)
	public PageResponse<PublicationResponse> findPublicSearchPage(String search, String author, int page, int size) {
		return findPublicSearchPage(search, author, null, null, null, null, page, size);
	}

	@Transactional(readOnly = true)
	public PageResponse<PublicationResponse> findPublicSearchPage(
			String search,
			String author,
			String language,
			String documentType,
			LocalDate startDate,
			LocalDate endDate,
			int page,
			int size
	) {
		return PageResponse.from(buildPublicSearch(search, author, language, documentType, startDate, endDate), page, size);
	}

	private List<PublicationResponse> buildPublicSearch(
			String search,
			String author,
			String language,
			String documentType,
			LocalDate startDate,
			LocalDate endDate
	) {
		String value = Optional.ofNullable(search).orElse("").trim();
		String authorFilter = Optional.ofNullable(author).orElse("").trim().toLowerCase();
		String languageFilter = Optional.ofNullable(language).orElse("").trim().toLowerCase();
		String documentTypeFilter = Optional.ofNullable(documentType).orElse("").trim().toLowerCase();
		List<String> terms = SearchText.terms(value);
		List<DocumentSummary> documents = value.isBlank()
				? documentRepository.findPublishedSummaries()
				: searchCandidates(terms);

		return matchAndRank(toResponses(documents.stream()
				.filter(DocumentSummary::isPublished)
				.toList()), terms, value)
				.stream()
				.filter(publication -> authorFilter.isBlank() || publication.author().toLowerCase().contains(authorFilter))
				.filter(publication -> languageFilter.isBlank() || matchesText(publication.language(), languageFilter))
				.filter(publication -> documentTypeFilter.isBlank() || matchesText(publication.documentType(), documentTypeFilter))
				.filter(publication -> startDate == null || publication.publicationDate() != null && !publication.publicationDate().isBefore(startDate))
				.filter(publication -> endDate == null || publication.publicationDate() != null && !publication.publicationDate().isAfter(endDate))
				.toList();
	}

	/**
	 * Documents qui contiennent le terme le plus long : c'est le plus selectif. Les autres
	 * termes sont verifies ensuite, dans n'importe quel ordre. Une recherche faite seulement
	 * de lettres isolees ne renvoie rien plutot que tout le catalogue.
	 */
	private List<DocumentSummary> searchCandidates(List<String> terms) {
		if (terms.isEmpty()) {
			return List.of();
		}
		String pivot = terms.stream().max(Comparator.comparingInt(String::length)).orElseThrow();
		return documentRepository.search(pivot);
	}

	/** Garde les documents qui contiennent tous les termes, le plus pertinent en premier. */
	private List<PublicationResponse> matchAndRank(List<PublicationResponse> publications, List<String> terms, String query) {
		if (terms.isEmpty() || publications.isEmpty()) {
			return publications;
		}
		Map<Long, String> vectors = new HashMap<>();
		documentRepository.findSearchVectors(publications.stream().map(PublicationResponse::id).toList())
				.forEach(row -> vectors.put((Long) row[0], row[1] == null ? "" : (String) row[1]));
		String phrase = SearchText.normalize(query);
		record Ranked(PublicationResponse publication, int score) {
		}
		return publications.stream()
				.map(publication -> new Ranked(publication, relevance(publication, vectors.getOrDefault(publication.id(), ""), terms, phrase)))
				.filter(ranked -> ranked.score() > 0)
				.sorted(Comparator.comparingInt(Ranked::score).reversed().thenComparingInt(ranked -> -ranked.publication().year()))
				.map(Ranked::publication)
				.toList();
	}

	/**
	 * Un terme pese davantage dans le titre (8) que dans les mots-cles ou les auteurs (4),
	 * la classification (2), le resume ou une traduction (1). Zero si un terme manque.
	 */
	static int relevance(PublicationResponse publication, String searchVector, List<String> terms, String phrase) {
		String title = SearchText.normalize(publication.title());
		String keywords = SearchText.normalize(String.join(" ", Optional.ofNullable(publication.keywords()).orElse(List.of()).stream()
				.filter(keyword -> keyword != null).toList()));
		String authors = SearchText.normalize(publication.author());
		String classification = SearchText.normalize(publication.classification());
		String summary = SearchText.normalize(publication.summary());
		int score = 0;
		for (String term : terms) {
			int termScore = title.contains(term) ? 8
					: keywords.contains(term) || authors.contains(term) ? 4
					: classification.contains(term) ? 2
					: summary.contains(term) || searchVector.contains(term) ? 1
					: 0;
			if (termScore == 0) {
				return 0;
			}
			score += termScore;
		}
		if (terms.size() > 1 && title.contains(phrase)) {
			score += 10;
		}
		return score;
	}

	@Transactional
	public PublicationResponse createPublication(PublicationRequest request, UserEntity currentUser) {
		return createPublication(request, null, currentUser);
	}

	@Transactional
	public PublicationResponse createPublication(PublicationRequest request, MultipartFile image, UserEntity currentUser) {
		LibrarianActions.require(currentUser, "ajouter une publication");
		validate(request);

		DocumentEntity document = documentRepository.save(new DocumentEntity(
				fileNameFromTitle(request.title()),
				null,
				0L,
				"TXT",
				request.title().trim(),
				DocumentStatus.A_VALIDER,
				toDocumentVisibility(request.visibility()),
				currentUser.getInstitution(),
				currentUser
		));
		String manualCoverPath = documentUploadService.storeCoverImage(image);
		document.updateCoverImagePath(manualCoverPath);
		documentCoverService.persistFromPath(document.getId(), manualCoverPath);
		metadataRepository.save(new MetadataEntity(
				document,
				request.title().trim(),
				null,
				LocalDate.of(request.year(), 1, 1),
				null,
				MetadataStatus.EN_ATTENTE
		));
		AuthorEntity author = findOrCreateAuthor(request.author().trim());
		documentAuthorRepository.save(new DocumentAuthorEntity(document, author, 1));
		findOrCreateKeywords(request.keywords()).forEach(keyword -> documentKeywordRepository.save(new DocumentKeywordEntity(document, keyword)));
		return toResponse(document);
	}

	@Transactional
	public PublicationResponse importDocument(MultipartFile file, Visibility visibility, UserEntity currentUser) {
		return importDocument(file, visibility, null, currentUser);
	}

	@Transactional
	public PublicationResponse importDocument(MultipartFile file, Visibility visibility, MultipartFile image, UserEntity currentUser) {
		LibrarianActions.require(currentUser, "importer un document");
		ImportedDocument imported = documentUploadService.importFile(file);
		DocumentEntity document = documentRepository.save(new DocumentEntity(
				imported.fileName(),
				imported.filePath(),
				imported.fileSize(),
				imported.mediaType(),
				imported.extractedText(),
				DocumentStatus.EN_ATTENTE,
				toDocumentVisibility(visibility == null ? Visibility.INSTITUTION : visibility),
				currentUser.getInstitution(),
				currentUser
		));
		String coverPath = documentUploadService.storeCoverImage(image);
		if (coverPath == null) {
			coverPath = documentUploadService.storePdfThumbnail(file);
		}
		document.updateCoverImagePath(coverPath);
		documentCoverService.persistFromPath(document.getId(), coverPath);
		documentFileService.persistFromPath(document.getId(), imported.filePath());
		metadataRepository.save(new MetadataEntity(
				document,
				titleFromFileName(imported.fileName()),
				null,
				null,
				null,
				MetadataStatus.EN_ATTENTE
		));
		eventPublisher.publishEvent(new DocumentImportedEvent(document.getId(), imported.filePath()));
		return toResponse(document);
	}

	@Transactional(readOnly = true)
	public StoredImage findCoverImage(long id, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		if (!isVisibleFor(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Cette image n'est pas accessible avec ce compte.");
		}
		// La base est le stockage durable ; le disque n'est qu'un repli pour les donnees anciennes.
		return documentCoverService.load(document.getId())
				.orElseGet(() -> documentUploadService.loadCoverImage(document.getCoverImagePath()));
	}

	/**
	 * Remplace l'image d'un document, par exemple par la figure la plus parlante de
	 * l'article plutot que sa premiere page. Reserve a l'administrateur.
	 */
	/** Le bibliothecaire choisit l'image de ses notices (photo, figure de l'article) pendant la validation. */
	@Transactional
	public PublicationResponse replaceCoverImage(long id, MultipartFile image, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		if (!canManage(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Ce document appartient a une autre institution.");
		}
		if (document.getStatus() == DocumentStatus.SUPPRIME) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "L'image d'un document supprime ne peut pas etre modifiee.");
		}
		return replaceCoverImage(id, image);
	}

	@Transactional
	public PublicationResponse replaceCoverImage(long id, MultipartFile image) {
		if (image == null || image.isEmpty()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "L'image est obligatoire.");
		}
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		String coverPath = documentUploadService.storeCoverImage(image);
		document.updateCoverImagePath(coverPath);
		documentCoverService.persistFromPath(document.getId(), coverPath);
		return toResponse(document);
	}

	@Transactional(readOnly = true)
	public StoredFile findDocumentFile(long id, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		if (!isVisibleFor(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Ce fichier n'est pas accessible avec ce compte.");
		}
		// La base est le stockage durable ; le disque n'est qu'un repli pour les donnees anciennes.
		return documentFileService.load(document.getId())
				.orElseGet(() -> documentUploadService.loadDocumentFile(document.getFilePath()));
	}

	@Transactional
	public PublicationResponse updateStatus(long id, PublicationStatusRequest request, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		LibrarianActions.require(currentUser, "changer le statut d'une publication");
		if (!canManage(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Ce document appartient a une autre institution.");
		}
		// Publier passe toujours par la validation de la notice : c'est elle qui garantit la relecture humaine.
		if (request.status() == PublicationStatus.PUBLIE) {
			throw new ApiException(HttpStatus.BAD_REQUEST,
					"Une notice ne peut etre publiee qu'en la validant : ouvrez-la dans la page de validation.");
		}
		if (request.status() == PublicationStatus.SUPPRIME) {
			throw new ApiException(HttpStatus.BAD_REQUEST,
					"Pour supprimer un document, utilisez la suppression (DELETE /api/v1/documents/{id}).");
		}
		if (request.status() != PublicationStatus.A_VALIDER) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "Ce statut est reserve au traitement interne.");
		}
		if (document.getStatus() != DocumentStatus.PUBLIE) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "Seule une notice publiee peut etre retiree du catalogue.");
		}
		document.updateStatus(DocumentStatus.A_VALIDER);
		auditLogRepository.save(new AuditLogEntity(
				currentUser,
				"RETRAIT_PUBLICATION",
				"documents",
				document.getId(),
				"Retirée du catalogue, remise à valider",
				ClientIpResolver.current()
		));
		return toResponse(document);
	}

	@Transactional
	public PublicationResponse deletePublication(long id, UserEntity currentUser) {
		DocumentEntity document = documentRepository.findById(id)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "La publication demandee est introuvable."));
		if (!canManage(document, currentUser)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "Cette publication ne peut pas etre supprimee avec ce compte.");
		}
		String previousStatus = document.getStatus().name();
		document.updateStatus(DocumentStatus.SUPPRIME);
		auditLogRepository.save(new AuditLogEntity(
				currentUser,
				"SUPPRESSION_DOCUMENT",
				"documents",
				document.getId(),
				"Document retiré (statut précédent : " + previousStatus + "). Le fichier et la notice restent en base pour la traçabilité.",
				ClientIpResolver.current()
		));
		return toResponse(document);
	}

	private boolean isVisibleFor(DocumentEntity document, UserEntity currentUser) {
		return isVisibleFor(document.getInstitution().getId(), document.getStatus(), document.getVisibility(), currentUser);
	}

	private boolean isVisibleFor(DocumentSummary document, UserEntity currentUser) {
		return isVisibleFor(document.institutionId(), document.status(), document.visibility(), currentUser);
	}

	private boolean isVisibleFor(Long institutionId, DocumentStatus status, DocumentVisibility visibility, UserEntity currentUser) {
		// Seul l'administrateur peut consulter l'archive de traçabilité. Les
		// bibliothécaires ne peuvent plus télécharger le fichier ou l'image supprimés.
		if (status == DocumentStatus.SUPPRIME) {
			return currentUser != null && currentUser.getRole() == UserRole.ADMIN;
		}
		if (currentUser != null && currentUser.getRole() == UserRole.ADMIN) {
			return true;
		}
		if (currentUser != null && institutionId.equals(currentUser.getInstitution().getId())) {
			return true;
		}
		return status == DocumentStatus.PUBLIE && visibility == DocumentVisibility.PUBLIC;
	}

	private boolean canManage(DocumentEntity document, UserEntity currentUser) {
		return currentUser.getRole() == UserRole.ADMIN
				|| document.getInstitution().getId().equals(currentUser.getInstitution().getId());
	}

	private boolean isInManagementScope(DocumentSummary document, UserEntity currentUser) {
		if (currentUser.getRole() == UserRole.ADMIN) {
			return true;
		}
		return document.institutionId().equals(currentUser.getInstitution().getId());
	}

	private boolean matchesText(String value, String filter) {
		return value != null && value.toLowerCase().contains(filter);
	}

	private void validate(PublicationRequest request) {
		if (isBlank(request.title()) || isBlank(request.author())) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "Le titre et l'auteur sont obligatoires.");
		}
		if (request.year() < 1900 || request.year() > 2100) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "L'annee de publication est invalide.");
		}
		if (request.visibility() == null) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "La visibilite est obligatoire.");
		}
	}

	private boolean isBlank(String value) {
		return value == null || value.trim().isBlank();
	}

	private String normalizeKeywords(List<String> keywords) {
		if (keywords == null) {
			return "";
		}
		return keywords.stream()
				.map(String::trim)
				.filter(keyword -> !keyword.isBlank())
				.collect(Collectors.joining(","));
	}

	private PublicationResponse toResponse(DocumentEntity document) {
		MetadataEntity metadata = metadataRepository.findByDocumentId(document.getId()).orElse(null);
		String author = documentAuthorRepository.findByDocument_IdOrderByAuthorOrderAsc(document.getId())
				.stream()
				.map(documentAuthor -> documentAuthor.getAuthor().getFullName())
				.collect(Collectors.joining(", "));
		List<String> keywords = documentKeywordRepository.findByDocument_Id(document.getId())
				.stream()
				.map(documentKeyword -> documentKeyword.getKeyword().getLibelle())
				.toList();
		return PublicationResponse.from(document, metadata, author, keywords);
	}

	private AuthorEntity findOrCreateAuthor(String fullName) {
		return authorRepository.findByFullNameIgnoreCase(fullName)
				.orElseGet(() -> authorRepository.save(new AuthorEntity(fullName, null)));
	}

	private List<KeywordEntity> findOrCreateKeywords(List<String> keywords) {
		return Optional.ofNullable(keywords).orElse(List.of()).stream()
				.map(String::trim)
				.filter(keyword -> !keyword.isBlank())
				.distinct()
				.map(keyword -> keywordRepository.findByLibelleIgnoreCase(keyword)
						.orElseGet(() -> keywordRepository.save(new KeywordEntity(keyword))))
				.toList();
	}

	private String fileNameFromTitle(String title) {
		String normalized = title.trim().toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
		return normalized.isBlank() ? "document.txt" : normalized + ".txt";
	}

	private String titleFromFileName(String fileName) {
		String cleanName = fileName == null ? "Document importe" : fileName;
		int index = cleanName.lastIndexOf('.');
		String withoutExtension = index < 0 ? cleanName : cleanName.substring(0, index);
		String normalized = withoutExtension.replace('-', ' ').replace('_', ' ').replaceAll("\\s+", " ").trim();
		return normalized.isBlank() ? "Document importe" : normalized;
	}

	private DocumentStatus toDocumentStatus(PublicationStatus status) {
		return DocumentStatus.valueOf(status.name());
	}

	private DocumentVisibility toDocumentVisibility(Visibility visibility) {
		return DocumentVisibility.valueOf(visibility.name());
	}
}
