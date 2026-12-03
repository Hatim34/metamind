package be.icc.metamind.publication;

import java.util.ArrayList;
import java.util.List;

import be.icc.metamind.document.DocumentAuthorRepository;
import be.icc.metamind.document.DocumentEntity;
import be.icc.metamind.document.DocumentKeywordRepository;
import be.icc.metamind.document.DocumentRepository;
import be.icc.metamind.document.MetadataRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Construit l'index de recherche d'un document : notice, auteurs, mots-cles et traductions.
 * Le catalogue s'affiche dans la langue du visiteur : un titre traduit doit donc etre
 * retrouve par la recherche, sinon on ne trouve pas ce que l'on voit a l'ecran.
 */
@Service
public class SearchIndexService {
	private static final Logger LOGGER = LoggerFactory.getLogger(SearchIndexService.class);

	private final DocumentRepository documentRepository;
	private final MetadataRepository metadataRepository;
	private final DocumentAuthorRepository documentAuthorRepository;
	private final DocumentKeywordRepository documentKeywordRepository;
	private final PublicationTranslationRepository translationRepository;
	private final TransactionTemplate transactionTemplate;
	private final boolean rebuildOnStartup;

	public SearchIndexService(
			DocumentRepository documentRepository,
			MetadataRepository metadataRepository,
			DocumentAuthorRepository documentAuthorRepository,
			DocumentKeywordRepository documentKeywordRepository,
			PublicationTranslationRepository translationRepository,
			PlatformTransactionManager transactionManager,
			@Value("${metamind.search.rebuild-on-startup:true}") boolean rebuildOnStartup
	) {
		this.documentRepository = documentRepository;
		this.metadataRepository = metadataRepository;
		this.documentAuthorRepository = documentAuthorRepository;
		this.documentKeywordRepository = documentKeywordRepository;
		this.translationRepository = translationRepository;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.rebuildOnStartup = rebuildOnStartup;
	}

	/** Texte a indexer ; la normalisation est faite par le document au moment de l'enregistrer. */
	@Transactional(readOnly = true)
	public String build(DocumentEntity document) {
		List<String> parts = new ArrayList<>();
		metadataRepository.findByDocumentId(document.getId()).ifPresentOrElse(metadata -> {
			parts.add(metadata.getTitre());
			parts.add(metadata.getResume());
			parts.add(metadata.getClassification());
			parts.add(metadata.getDoi());
		}, () -> parts.add(document.getFileName()));
		documentAuthorRepository.findByDocument_IdOrderByAuthorOrderAsc(document.getId())
				.forEach(link -> parts.add(link.getAuthor().getFullName()));
		documentKeywordRepository.findByDocument_Id(document.getId())
				.forEach(link -> parts.add(link.getKeyword().getLibelle()));
		translationRepository.findByDocument_Id(document.getId()).forEach(translation -> {
			parts.add(translation.getTitle());
			parts.add(translation.getSummary());
			parts.add(translation.getKeywordsJson());
			parts.add(translation.getClassification());
		});
		return String.join(" ", parts.stream().filter(part -> part != null && !part.isBlank()).toList());
	}

	/** Apres une traduction : le document est relu dans sa propre transaction. */
	@Transactional
	public void refresh(long documentId) {
		documentRepository.findById(documentId).ifPresent(document -> document.updateSearchVector(build(document)));
	}

	/**
	 * Les documents deja publies recoivent le nouvel index au demarrage, sans migration :
	 * un document par transaction, en arriere-plan, pour ne pas retarder l'ouverture du site.
	 */
	@Async
	@EventListener(ApplicationReadyEvent.class)
	public void rebuildAll() {
		if (!rebuildOnStartup) {
			return;
		}
		List<Long> ids = documentRepository.findAllIds();
		int updated = 0;
		for (Long id : ids) {
			Boolean changed = transactionTemplate.execute(status -> documentRepository.findById(id).map(document -> {
				String before = document.getSearchVector();
				document.updateSearchVector(build(document));
				return !document.getSearchVector().equals(before);
			}).orElse(false));
			if (Boolean.TRUE.equals(changed)) {
				updated++;
			}
		}
		LOGGER.info("Index de recherche reconstruit : {} documents mis a jour sur {}.", updated, ids.size());
	}
}
