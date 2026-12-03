package be.icc.metamind.publication;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import be.icc.metamind.document.AuthorRepository;
import be.icc.metamind.document.DocumentAuthorRepository;
import be.icc.metamind.document.DocumentEntity;
import be.icc.metamind.document.DocumentKeywordRepository;
import be.icc.metamind.document.DocumentRepository;
import be.icc.metamind.document.DocumentStatus;
import be.icc.metamind.document.DocumentVisibility;
import be.icc.metamind.document.KeywordRepository;
import be.icc.metamind.document.MetadataAuthorRequest;
import be.icc.metamind.document.MetadataRepository;
import be.icc.metamind.document.MetadataService;
import be.icc.metamind.document.MetadataValidationRequest;
import be.icc.metamind.document.SearchText;
import be.icc.metamind.institution.InstitutionEntity;
import be.icc.metamind.institution.InstitutionRepository;
import be.icc.metamind.support.TestDocumentFactory;
import be.icc.metamind.user.PasswordService;
import be.icc.metamind.user.UserEntity;
import be.icc.metamind.user.UserRepository;
import be.icc.metamind.user.UserRole;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional
class CatalogueSearchTests {
	@Autowired
	private InstitutionRepository institutionRepository;
	@Autowired
	private DocumentRepository documentRepository;
	@Autowired
	private MetadataRepository metadataRepository;
	@Autowired
	private AuthorRepository authorRepository;
	@Autowired
	private KeywordRepository keywordRepository;
	@Autowired
	private DocumentAuthorRepository documentAuthorRepository;
	@Autowired
	private DocumentKeywordRepository documentKeywordRepository;
	@Autowired
	private PublicationTranslationRepository translationRepository;
	@Autowired
	private SearchIndexService searchIndexService;
	@Autowired
	private PublicationService publicationService;
	@Autowired
	private MetadataService metadataService;
	@Autowired
	private UserRepository userRepository;
	@Autowired
	private PasswordService passwordService;

	private InstitutionEntity institution;

	@BeforeEach
	void createInstitution() {
		institution = institutionRepository.save(new InstitutionEntity("INST-S", "Institution S", "institution-s.example"));
	}

	@Test
	void normalizesAccentsCaseAndPunctuation() {
		assertThat(SearchText.normalize("  L'École  NUMÉRIQUE, cœur ")).isEqualTo("l ecole numerique coeur");
		assertThat(SearchText.terms("Saegerman, Claude x")).containsExactly("saegerman", "claude");
	}

	@Test
	void findsEveryWordInAnyOrder() {
		publish("Stingless bees in Ecuador", "Claude Saegerman", List.of("pollinators"));

		assertThat(titles("Saegerman Claude")).containsExactly("Stingless bees in Ecuador");
		assertThat(titles("bees ecuador")).containsExactly("Stingless bees in Ecuador");
		assertThat(titles("bees zebra")).isEmpty();
	}

	@Test
	void ignoresAccentsOnBothSides() {
		publish("École et numérique", "Mina Laurent", List.of("pédagogie"));

		assertThat(titles("ecole")).containsExactly("École et numérique");
		assertThat(titles("PEDAGOGIE")).containsExactly("École et numérique");
	}

	@Test
	void findsTheTranslationShownToTheVisitor() {
		DocumentEntity document = publish("Stingless bees in Ecuador", "Claude Saegerman", List.of("pollinators"));
		translationRepository.save(new PublicationTranslationEntity(document, "fr", "empreinte",
				"Les abeilles sans dard en Équateur", "Un aperçu de leur élevage.", "[\"abeilles sans dard\"]", "test"));
		searchIndexService.refresh(document.getId());

		assertThat(titles("abeilles equateur")).containsExactly("Stingless bees in Ecuador");
	}

	@Test
	void keepsTranslationsWhenAnUnchangedNoticeIsPublishedAgain() {
		DocumentEntity document = publish("Stingless bees in Ecuador", "Claude Saegerman", List.of("pollinators"));
		translationRepository.save(new PublicationTranslationEntity(document, "fr", "empreinte",
				"Les abeilles sans dard en Équateur", null, "[]", "test"));
		UserEntity librarian = userRepository.save(new UserEntity("Sarah", "Lemaire", "sarah@institution-s.example",
				passwordService.hash("06558405"), UserRole.LIBRARIAN, institution));

		// Seule la visibilite change : aucune traduction n'est refaite, l'index doit la garder.
		metadataService.validateMetadata(document.getId(), new MetadataValidationRequest(
				"Stingless bees in Ecuador", null, LocalDate.of(2025, 1, 1), null, DocumentVisibility.PUBLIC,
				List.of(new MetadataAuthorRequest("Claude Saegerman", null)), List.of("pollinators"), null, null, null), librarian);

		assertThat(titles("abeilles")).containsExactly("Stingless bees in Ecuador");
	}

	@Test
	void ignoresSingleLetters() {
		publish("Indexation multilingue", "Mina Laurent", List.of("index"));

		assertThat(titles("x")).isEmpty();
	}

	@Test
	void ranksTitleMatchesFirst() {
		publish("Analyse des pollinisateurs", "Ana Costa", List.of("metadonnees"));
		publish("Metadonnees des bibliotheques", "Ana Costa", List.of("catalogage"));

		assertThat(titles("metadonnees")).containsExactly("Metadonnees des bibliotheques", "Analyse des pollinisateurs");
	}

	private DocumentEntity publish(String title, String author, List<String> keywords) {
		DocumentEntity document = new TestDocumentFactory(documentRepository, metadataRepository, authorRepository, keywordRepository,
				documentAuthorRepository, documentKeywordRepository)
				.create(title, author, 2025, DocumentStatus.PUBLIE, DocumentVisibility.PUBLIC, keywords, institution, null);
		searchIndexService.refresh(document.getId());
		return document;
	}

	private List<String> titles(String query) {
		return publicationService.findPublicSearchPage(query, null, 0, 100).contenu().stream()
				.map(PublicationResponse::title)
				.toList();
	}
}
